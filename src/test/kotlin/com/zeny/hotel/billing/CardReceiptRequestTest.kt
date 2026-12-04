package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O cartão TEF na conta (D4 da E03 do M7): o pedido de recebimento por cartão cria a intenção TEF sem cobrança Pix; o
 * `card-result` aprovado grava a venda (`RECORDED`) e o pagamento nasce pela regra H4 com NSU, autorização, bandeira
 * e 4 últimos, uma só vez, com `card.verification = UNVERIFIED` no pedido e no pagamento; recusado, vencido e as
 * recusas do contrato por `code` não registram pagamento; o reporte não depende da conta nem do turno.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por critério
class CardReceiptRequestTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val expiry: TefExpiryJob,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing

    private fun cardBody(
        method: String = "CREDIT_CARD",
        expiresInMinutes: Int? = null,
    ): Map<String, Any?> =
        mapOf(
            "method" to method,
            "amount" to ReceiptRequestFixtures.AMOUNT,
            "card" to mapOf("mode" to "TEF"),
        ) + mapOf("expiresInMinutes" to expiresInMinutes).filterValues { it != null }

    private fun request(
        folio: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?> = cardBody(),
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/folios/$folio/receipt-requests", auth, body)

    private fun cardRequest(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        body: Map<String, Any?> = cardBody(),
    ): UUID =
        with(billing) {
            val response = request(folio, operator.auth, body)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            response.expect(201).uuid("id")
        }

    private fun report(
        folio: UUID,
        request: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?> = approved(),
        idempotencyKey: String? = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/receipt-requests/$request/card-result",
            auth,
            body,
            idempotencyKey,
        )

    private fun approved(
        nsu: String = newNsu(),
        amount: String = ReceiptRequestFixtures.AMOUNT,
    ): Map<String, Any?> =
        mapOf(
            "terminalId" to "T-01",
            "acquirer" to "STONE",
            "nsu" to nsu,
            "authorizationCode" to "A1B2C3",
            "brand" to "VISA",
            "last4" to "4242",
            "amount" to amount,
            "approved" to true,
        )

    private fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    private fun statusOfIntent(request: UUID): String =
        jdbc
            .sql("SELECT status FROM payments.payment_intent WHERE id = :id")
            .param("id", receipts.intentOf(request))
            .query(String::class.java)
            .single()

    @Test
    fun `a card request creates the TEF intent with no Pix charge and no payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)

            val response = request(folio, cashier.auth)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            val created = response.expect(201)
            created["method"].asString() shouldBe "CREDIT_CARD"
            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["pix"].isNull shouldBe true
            created["card"]["mode"].asString() shouldBe "TEF"
            created["card"]["terminalId"].isNull shouldBe true
            val intent = receipts.intentOf(created.uuid("id"))
            jdbc
                .sql("SELECT provider FROM payments.payment_intent WHERE id = :id")
                .param("id", intent)
                .query(String::class.java)
                .single() shouldBe "TEF"
            jdbc
                .sql("SELECT count(*) FROM payments.pix_charge WHERE intent_id = :id")
                .param("id", intent)
                .query(Long::class.java)
                .single() shouldBe 0L
            receipts.paymentsOf(folio) shouldBe emptyList()
            request(folio, cashier.auth, cardBody("DEBIT_CARD")).expect(201)["method"].asString() shouldBe "DEBIT_CARD"
        }

    @Test
    fun `the card form is validated against the method`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)

            val noCard = mapOf("method" to "CREDIT_CARD", "amount" to ReceiptRequestFixtures.AMOUNT)
            request(folio, cashier.auth, noCard).problem(422, "RECEIPT_REQUEST_METHOD_NOT_SUPPORTED")
            val pixWithCard = cardBody("PIX")
            request(folio, cashier.auth, pixWithCard).problem(422, "RECEIPT_REQUEST_METHOD_NOT_SUPPORTED")
            request(folio, cashier.auth, cardBody("CASH")).problem(422, "RECEIPT_REQUEST_METHOD_NOT_SUPPORTED")
            val badValidity =
                request(folio, cashier.auth, cardBody(expiresInMinutes = 61)).problem(400, "PAYMENT_INTENT_INVALID")
            badValidity["errors"][0]["field"].asString() shouldBe "expiresInMinutes"
            val badMode = cardBody() + ("card" to mapOf("mode" to "POS"))
            request(folio, cashier.auth, badMode).problem(400, "VALIDATION_FAILED")
            val unknown = cardBody() + ("card" to mapOf("mode" to "TEF", "pan" to "4111111111111111"))
            request(folio, cashier.auth, unknown).problem(400, "VALIDATION_FAILED")
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    @Test
    @Suppress("LongMethod") // a resposta, o pagamento, as leituras e a repetição
    fun `an approved report records one payment by rule H4 with the card references and UNVERIFIED`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val key = UuidV7.generate().toString()
            val body = approved(nsu = "NSU000123")

            val first = report(folio, request, cashier.auth, body, key)

            withClue(first.getContentAsString(Charsets.UTF_8)) { first.status shouldBe 200 }
            first.expect(200)["outcome"].asString() shouldBe "RECORDED"
            receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
            receipts.receipt(request).status shouldBe "RECORDED"
            val payment = receipts.paymentsOf(folio).single()
            payment.method shouldBe "CREDIT_CARD"
            payment.receivedBy shouldBe cashier.id
            val stored =
                jdbc
                    .sql(
                        "SELECT nsu, authorization_code, card_brand, card_last4 FROM billing.payment WHERE id = :id",
                    ).param("id", payment.id)
                    .query { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) }
                    .single()
            stored shouldBe listOf("NSU000123", "A1B2C3", "VISA", "4242")

            val paymentRead = call(GET, "/api/v1/folios/$folio/payments/${payment.id}", cashier.auth).expect(200)
            paymentRead["card"]["mode"].asString() shouldBe "TEF"
            paymentRead["card"]["terminalId"].asString() shouldBe "T-01"
            paymentRead["card"]["acquirer"].asString() shouldBe "STONE"
            paymentRead["card"]["verification"].asString() shouldBe "UNVERIFIED"
            val receiptRead = call(GET, "/api/v1/folios/$folio/receipt-requests/$request", cashier.auth).expect(200)
            receiptRead["card"]["verification"].asString() shouldBe "UNVERIFIED"
            receiptRead["card"]["terminalId"].asString() shouldBe "T-01"
            val listed = call(GET, "/api/v1/folios/$folio/payments", cashier.auth).expect(200)
            listed["items"][0]["card"]["verification"].asString() shouldBe "UNVERIFIED"

            val replay = report(folio, request, cashier.auth, body, key)
            replay.status shouldBe 200
            replay.expect(200)["outcome"].asString() shouldBe "RECORDED"
            // O pedido já está RECORDED: o `payments` decide, e o mesmo reporte com outra chave é o mesmo resultado.
            val again = report(folio, request, cashier.auth, body)
            withClue(again.getContentAsString(Charsets.UTF_8)) { again.status shouldBe 200 }
            again.expect(200)["outcome"].asString() shouldBe "RECORDED"
            // Um NSU novo aprovado numa intenção já confirmada é divergência, sem segundo pagamento.
            val other = report(folio, request, cashier.auth, approved())
            withClue(other.getContentAsString(Charsets.UTF_8)) { other.status shouldBe 200 }
            other.expect(200)["outcome"].asString() shouldBe "DISCREPANCY"
            receipts.paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `the same report repeated before the confirmation gives the same outcome and one payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val body = approved()
            val pool = Executors.newFixedThreadPool(2)
            val barrier = CyclicBarrier(2)

            val responses =
                try {
                    List(2) {
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                report(folio, request, cashier.auth, body)
                            },
                        )
                    }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }

            responses.forEach { response ->
                withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
                response.expect(200)["outcome"].asString() shouldBe "RECORDED"
            }
            receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
            receipts.paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `the card-result body is strict about unknown fields and the type of approved`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)

            val extra = report(folio, request, cashier.auth, approved() + ("pan" to "4111111111111111"))
            extra.problem(400, "VALIDATION_FAILED")
            extra.getContentAsString(Charsets.UTF_8).let {
                it shouldContain "\"pan\""
                it shouldNotContain "4111111111111111"
            }
            listOf<Any>(1, 0, "true", "false").forEach { value ->
                withClue("approved=$value") {
                    report(folio, request, cashier.auth, approved() + ("approved" to value))
                        .problem(400, "VALIDATION_FAILED")
                }
            }
            report(folio, request, cashier.auth, approved() + ("nsu" to 123456)).problem(400, "VALIDATION_FAILED")
            report(folio, request, cashier.auth, approved() + ("amount" to 150)).problem(400, "VALIDATION_FAILED")
            statusOfIntent(request) shouldBe "PENDING"
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    @Test
    fun `a declined report is DECLINED, records no payment and leaves nothing to confirm`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val declined =
                mapOf(
                    "terminalId" to "T-01",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "approved" to false,
                    "declineCode" to "51",
                )

            val response = report(folio, request, cashier.auth, declined)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            response.expect(200)["outcome"].asString() shouldBe "DECLINED"
            statusOfIntent(request) shouldBe "FAILED"
            receipts.receipt(request).status shouldBe "AWAITING_PAYMENT"
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    @Test
    fun `an approved report after the validity is a DISCREPANCY and records no payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier, cardBody(expiresInMinutes = 1))
            clock.advance(Duration.ofMinutes(2))
            expiry.run()
            statusOfIntent(request) shouldBe "EXPIRED"

            val response = report(folio, request, cashier.auth)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            response.expect(200)["outcome"].asString() shouldBe "DISCREPANCY"
            receipts.paymentsOf(folio) shouldBe emptyList()
            receipts.receipt(request).status shouldBe "AWAITING_PAYMENT"
        }

    @Test
    @Suppress("LongMethod") // uma recusa do contrato por code, com a prova de que nada foi gravado
    fun `the refusals of the contract write no payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)

            report(folio, request, cashier.auth, approved(amount = "149.99")).problem(422, "CARD_AMOUNT_MISMATCH")
            report(folio, request, cashier.auth, approved() - "nsu").problem(400, "PAYMENT_INTENT_INVALID")
            val pan = report(folio, request, cashier.auth, approved(nsu = "4111111111111111"))
            pan.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            pan.getContentAsString(Charsets.UTF_8) shouldNotContain "4111111111111111"
            report(folio, request, cashier.auth, idempotencyKey = null).problem(400, "IDEMPOTENCY_KEY_REQUIRED")
            report(folio, UuidV7.generate(), cashier.auth).problem(404, "RECEIPT_REQUEST_NOT_FOUND")
            val otherFolio = openFolio()
            report(otherFolio, request, cashier.auth).problem(404, "RECEIPT_REQUEST_NOT_FOUND")
            val outsider =
                iam.createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                )
            report(folio, request, asUser(outsider.id.value)).problem(403, "PERMISSION_DENIED")
            receipts.paymentsOf(folio) shouldBe emptyList()
            statusOfIntent(request) shouldBe "PENDING"

            val pix =
                jdbc
                    .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
                    .param("id", folio)
                    .query(Long::class.java)
                    .single()
            pix shouldBe 1L
        }

    @Test
    fun `the same terminal and NSU for another request is a CARD_REPORT_CONFLICT with no second payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val first = cardRequest(folio, cashier)
            val second = cardRequest(folio, cashier)
            val body = approved()
            report(folio, first, cashier.auth, body).expect(200)["outcome"].asString() shouldBe "RECORDED"

            report(folio, second, cashier.auth, body).problem(409, "CARD_REPORT_CONFLICT")

            statusOfIntent(second) shouldBe "PENDING"
            receipts.awaitListener(receipts.intentOf(first)) shouldBe "COMPLETED"
            receipts.paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `an approval contradicting a recorded decline of the same NSU is a DISCREPANCY with no payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val declined =
                mapOf(
                    "terminalId" to "T-01",
                    "nsu" to "NSUDECL1",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "approved" to false,
                    "declineCode" to "51",
                )
            report(folio, request, cashier.auth, declined).expect(200)["outcome"].asString() shouldBe "DECLINED"
            val rows = "SELECT count(*) FROM payments.card_transaction WHERE intent_id = :id"
            val before =
                jdbc
                    .sql(rows)
                    .param("id", receipts.intentOf(request))
                    .query(Long::class.java)
                    .single()

            // E39 do M7: era o 409 sem rastro (c2 da E03); a intenção já é final, então é a divergência (H14 a).
            report(folio, request, cashier.auth, approved(nsu = "NSUDECL1")).expect(200)["outcome"].asString() shouldBe
                "DISCREPANCY"

            jdbc
                .sql(rows)
                .param("id", receipts.intentOf(request))
                .query(Long::class.java)
                .single() shouldBe before
            jdbc
                .sql("SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :id")
                .param("id", receipts.intentOf(request))
                .query(String::class.java)
                .list() shouldBe listOf("CARD_APPROVED_AFTER_DECLINE")
            statusOfIntent(request) shouldBe "FAILED"
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    @Test
    fun `a report on a request that is not a card one is RECEIPT_REQUEST_NOT_CARD`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val pix = UuidV7.generate()
            val intent = UuidV7.generate()
            jdbc
                .sql(
                    "INSERT INTO billing.receipt_request (id, folio_id, method, payment_intent_id, amount, deposit, " +
                        "requested_shift_id, requested_by, requested_at, status, version) " +
                        "SELECT :id, :folio, 'PIX', :intent, 10, false, s.id, s.operator_id, now(), " +
                        "'AWAITING_PAYMENT', 0 FROM billing.cashier_shift s WHERE s.operator_id = :by",
                ).param("id", pix)
                .param("folio", folio)
                .param("intent", intent)
                .param("by", cashier.id)
                .update()

            report(folio, pix, cashier.auth).problem(409, "RECEIPT_REQUEST_NOT_CARD")
        }

    @Test
    fun `the report does not depend on the folio or the shift, the payment is left to be allocated`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shift = openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            call(POST, "/api/v1/folios/$folio/close", admin).expect(200)
            closeShiftOf(shift, cashier)

            val response = report(folio, request, cashier.auth)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            response.expect(200)["outcome"].asString() shouldBe "RECORDED"
            receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
            receipts.receipt(request).status shouldBe "UNALLOCATED"
            receipts.receipt(request).paymentId.shouldBeNull()
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    private fun closeShiftOf(
        shift: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ) {
        with(billing) { receipts.closeShift(shift, operator).expect(200) }
    }

    private companion object {
        const val NSU_LENGTH = 14
        const val TIMEOUT_SECONDS = 30L
    }
}
