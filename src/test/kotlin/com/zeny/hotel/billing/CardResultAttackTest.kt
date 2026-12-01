package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.payments.withTef
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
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
 * Ataque pelo HTTP ao `card-result` e ao reembolso manual do TEF (E03 do M7): número de cartão com sufixo de CVV em
 * cada campo (400, sem eco, sem linha, sem log), o contrato por `code` quando o par já está gravado (o `409` vence o
 * resultado do reporte, que nunca vira `DECLINED`), o reporte simultâneo à expiração por job com transações reais e o
 * limite do reembolso manual do cartão TEF depois da regra D5.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por ataque
class CardResultAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val expiry: TefExpiryJob,
    @Autowired private val properties: PaymentsProperties,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val billing get() = receipts.billing

    private fun cardRequest(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        minutes: Int? = null,
    ): UUID =
        with(billing) {
            val body =
                mapOf(
                    "method" to "CREDIT_CARD",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "card" to mapOf("mode" to "TEF"),
                ) +
                    mapOf("expiresInMinutes" to minutes).filterValues { it != null }
            call(POST, "/api/v1/folios/$folio/receipt-requests", operator.auth, body).expect(201).uuid("id")
        }

    private fun report(
        folio: UUID,
        request: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?>,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/receipt-requests/$request/card-result",
            auth,
            body,
            UuidV7.generate().toString(),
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

    private fun rows(request: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.card_transaction WHERE intent_id = :id")
            .param("id", receipts.intentOf(request))
            .query(Long::class.java)
            .single()

    @Test
    fun `a card number with a CVV suffix in any field is 400, never echoed, stored or logged`(output: CapturedOutput) {
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            // O PAN de 19 dígitos com CVV em terminalId e acquirer é o defeito do CardReportPanSuffixTest (passa pelos
            // padrões e não pelo Luhn); aqui ficam as variantes recusadas, para o teste não deixar PAN gravado no
            // banco compartilhado.
            val variants = listOf("4111111111111111 123", "4111-1111-1111-1111/123", "4111 1111 1111 1111")
            val accepted = mutableListOf<String>()
            val echoed = mutableListOf<String>()

            listOf(
                "terminalId",
                "acquirer",
                "nsu",
                "authorizationCode",
                "brand",
                "last4",
                "declineCode",
            ).forEach { field ->
                (
                    variants +
                        if (field in
                            HOSTILE_ONLY_HERE
                        ) {
                            listOf("4111111111111111123")
                        } else {
                            emptyList()
                        }
                ).forEach { pan ->
                    val response = report(folio, request, cashier.auth, approved() + (field to pan))
                    if (response.status != 400) accepted += "$field=$pan -> ${response.status}"
                    if (response.getContentAsString(Charsets.UTF_8).contains("4111")) echoed += "$field=$pan"
                }
            }
            withClue("aceitos: $accepted") { accepted shouldBe emptyList() }
            withClue("ecoados: $echoed") { echoed shouldBe emptyList() }
            rows(request) shouldBe 0L
            receipts.paymentsOf(folio) shouldBe emptyList()
            output.all shouldNotContain "4111111111111111"
            output.all shouldNotContain "4111 1111 1111 1111"
            output.all shouldNotContain "4111-1111-1111-1111"
        }
    }

    @Test
    fun `a recorded pair reported again as declined is a 409 conflict, never DECLINED`() {
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val body = approved()
            report(folio, request, cashier.auth, body).expect(200)["outcome"].asString() shouldBe "RECORDED"

            val declined = body + mapOf("approved" to false, "declineCode" to "51")
            report(folio, request, cashier.auth, declined).problem(409, "CARD_REPORT_CONFLICT")
            report(folio, request, cashier.auth, approved(nsu = body["nsu"] as String, amount = "1.00"))
                .problem(409, "CARD_REPORT_CONFLICT")
            report(folio, request, cashier.auth, body + ("authorizationCode" to "ZZZ999"))
                .problem(409, "CARD_REPORT_CONFLICT")
            rows(request) shouldBe 1L
        }
    }

    @Test
    fun `a discrepant report is idempotent over HTTP and its pair cannot be reported for another request`() {
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier, minutes = 1)
            val other = cardRequest(folio, cashier)
            clock.advance(Duration.ofMinutes(2))
            expiry.run()
            val body = approved()

            report(folio, request, cashier.auth, body).expect(200)["outcome"].asString() shouldBe "DISCREPANCY"
            report(folio, request, cashier.auth, body).expect(200)["outcome"].asString() shouldBe "DISCREPANCY"
            report(folio, other, cashier.auth, body).problem(409, "CARD_REPORT_CONFLICT")

            rows(request) shouldBe 1L
            rows(other) shouldBe 0L
            receipts.paymentsOf(folio) shouldBe emptyList()
        }
    }

    @Test
    fun `the card-result racing the expiry job is RECORDED with one payment or DISCREPANCY with none, never a 500`() {
        with(billing) {
            repeat(ROUNDS) {
                val folio = openFolio()
                val cashier = receipts.cashier()
                openShift(cashier.auth)
                val request = cardRequest(folio, cashier, minutes = 1)
                clock.advance(Duration.ofMinutes(2))
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)

                val response =
                    try {
                        val job =
                            pool.submit(
                                Callable {
                                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    expiry.run()
                                },
                            )
                        val call =
                            pool.submit(
                                Callable {
                                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    report(folio, request, cashier.auth, approved())
                                },
                            )
                        job.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        call.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    } finally {
                        pool.shutdownNow()
                    }

                withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
                val outcome = response.expect(200)["outcome"].asString()
                rows(request) shouldBe 1L
                if (outcome == "RECORDED") {
                    receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
                    receipts.paymentsOf(folio).size shouldBe 1
                } else {
                    outcome shouldBe "DISCREPANCY"
                    receipts.paymentsOf(folio) shouldBe emptyList()
                }
            }
        }
    }

    @Test
    fun `a 403 on the card-result writes nothing and an authorized operator can repeat the same report`() {
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            val outsider =
                this@CardResultAttackTest.iam.createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                )
            val body = approved()
            val key = UuidV7.generate().toString()
            val path = "/api/v1/folios/$folio/receipt-requests/$request/card-result"

            call(POST, path, asUser(outsider.id.value), body, key).problem(403, "PERMISSION_DENIED")
            rows(request) shouldBe 0L
            // O 403 não impede a repetição por um operador autorizado: nem com a chave nova, nem com a mesma chave.
            call(POST, path, cashier.auth, body, UuidV7.generate().toString())
                .expect(200)["outcome"]
                .asString() shouldBe "RECORDED"
            val sameKey = call(POST, path, cashier.auth, body, key)
            withClue(sameKey.getContentAsString(Charsets.UTF_8)) { sameKey.status shouldBe 200 }
            sameKey.expect(200)["outcome"].asString() shouldBe "RECORDED"
            rows(request) shouldBe 1L
        }
    }

    @Test
    fun `the manual refund of a TEF payment with the TEF switched off still respects the refundable limit`() {
        with(billing) {
            val folio = openFolio()
            val manager = refunds.manager()
            val payer = receipts.cashier()
            openShift(payer.auth)
            val request = cardRequest(folio, payer)
            report(folio, request, payer.auth, approved()).expect(200)
            receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
            val payment = receipts.paymentsOf(folio).single().id

            fun refund(amount: String) =
                call(
                    POST,
                    "/api/v1/folios/$folio/payments/$payment/refund",
                    manager.auth,
                    mapOf("amount" to amount, "reason" to "Devolvido fora"),
                )

            // Com o TEF ligado o estorno vai pelo pedido integrado (H14 c, E25): o manual só passa com ele desligado.
            properties.withTef(false) {
                withClue("100.00 of 150.00") { refund("100.00").status shouldBe 201 }
                val over = refund("100.00")
                over.problem(422, "REFUND_EXCEEDS_REFUNDABLE")
            }
        }
    }

    private companion object {
        const val NSU_LENGTH = 14
        val HOSTILE_ONLY_HERE = setOf("nsu", "authorizationCode", "brand", "last4", "declineCode")
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
