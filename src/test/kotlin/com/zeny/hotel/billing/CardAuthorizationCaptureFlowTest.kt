package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardPaymentsTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * A captura da caução integrada TEF pela conta (D4 da E04 do M7): o pedido de recebimento da captura nasce
 * `AWAITING_PAYMENT` com `card.mode = TEF` no turno de quem pediu; o `card-result` aprovado grava a venda `CAPTURE` e o
 * pagamento nasce uma só vez, com o NSU e a autorização da captura; a leitura do pedido de caução mostra o capturado, o
 * liberado e o pedido de recebimento; as recusas não gravam pedido de recebimento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por critério
class CardAuthorizationCaptureFlowTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val terminal = CardPaymentsTestSupport(payments, jdbc)

    /** Uma caução TEF de 500,00 pedida e aprovada pelo terminal; devolve o id do pedido de caução. */
    private fun authorized(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): UUID =
        with(billing) {
            val created =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests",
                    operator.auth,
                    mapOf("amount" to "500.00", "card" to mapOf("mode" to "TEF")),
                ).expect(201)
            val id = created.uuid("id")
            payments.reportCardAuthorizationResult(
                CardAuthorizationId(authorizationOf(id)),
                terminal.approved(amount = "500.00", terminal = "T-01"),
            )
            id
        }

    private fun authorizationOf(id: UUID): UUID =
        jdbc
            .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id)
            .query(UUID::class.java)
            .single()

    private fun capture(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
        amount: String,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
            operator.auth,
            mapOf("amount" to amount),
        )

    private fun report(
        folio: UUID,
        receipt: UUID,
        operator: ReceiptRequestFixtures.Operator,
        nsu: String,
        amount: String,
        key: String = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/receipt-requests/$receipt/card-result",
            operator.auth,
            mapOf(
                "terminalId" to "T-01",
                "acquirer" to "STONE",
                "nsu" to nsu,
                "authorizationCode" to "CAP123",
                "brand" to "VISA",
                "last4" to "1234",
                "amount" to amount,
                "approved" to true,
            ),
            key,
        )

    private fun receiptRequestRows(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun readRequest(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ) = with(billing) {
        call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator.auth).expect(200)
    }

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: pedir, reportar, ler e repetir
    fun `a partial capture records one payment of the captured amount in the shift of who asked`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shift = openShift(cashier.auth)
            val id = authorized(folio, cashier)

            val response = capture(folio, id, cashier, "300.00")

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            val created = response.expect(201)
            val receipt = created.uuid("id")
            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["method"].asString() shouldBe "CREDIT_CARD"
            created["amount"].asString() shouldBe "300.00"
            created["deposit"].asBoolean() shouldBe false
            created["card"]["mode"].asString() shouldBe "TEF"
            created["card"]["requestStatus"].isNull shouldBe true
            response.getHeader("Location") shouldBe "/api/v1/folios/$folio/receipt-requests/$receipt"
            receipts.paymentsOf(folio) shouldBe emptyList()
            readRequest(folio, id, cashier)["captureReceiptRequestId"].asString() shouldBe receipt.toString()

            val key = UuidV7.generate().toString()
            val first = report(folio, receipt, cashier, "CAPNSU001", "300.00", key)

            withClue(first.getContentAsString(Charsets.UTF_8)) { first.status shouldBe 200 }
            first.expect(200)["outcome"].asString() shouldBe "RECORDED"
            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            receipts.receipt(receipt).status shouldBe "RECORDED"
            val payment = receipts.paymentsOf(folio).single()
            payment.method shouldBe "CREDIT_CARD"
            payment.amount shouldBe "300.00"
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            jdbc
                .sql("SELECT nsu, authorization_code FROM billing.payment WHERE id = :id")
                .param("id", payment.id)
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .single() shouldBe ("CAPNSU001" to "CAP123")
            val read = readRequest(folio, id, cashier)
            read["status"].asString() shouldBe "CAPTURED"
            read["capturedAmount"].asString() shouldBe "300.00"
            read["releasedAmount"].asString() shouldBe "200.00"
            read["captureReceiptRequestId"].asString() shouldBe receipt.toString()

            // O reporte repetido (mesma chave e chave nova) não cria um segundo pagamento.
            report(folio, receipt, cashier, "CAPNSU001", "300.00", key).status shouldBe 200
            report(folio, receipt, cashier, "CAPNSU001", "300.00").status shouldBe 200
            receipts.paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `a total capture releases nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)
            val receipt = capture(folio, id, cashier, "500.00").expect(201).uuid("id")

            report(folio, receipt, cashier, "CAPNSU002", "500.00").expect(200)["outcome"].asString() shouldBe "RECORDED"

            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            val read = readRequest(folio, id, cashier)
            read["status"].asString() shouldBe "CAPTURED"
            read["capturedAmount"].asString() shouldBe "500.00"
            read["releasedAmount"].asString() shouldBe "0.00"
            receipts.paymentsOf(folio).single().amount shouldBe "500.00"
        }

    @Test
    fun `a capture above the authorized amount is refused and no receipt request is stored`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)

            capture(folio, id, cashier, "500.01").problem(422, "CARD_CAPTURE_EXCEEDS_AUTHORIZED")

            receiptRequestRows(folio) shouldBe 0L
            readRequest(folio, id, cashier)["captureReceiptRequestId"].isNull shouldBe true
        }

    @Test
    fun `a capture without an open shift is CASHIER_SHIFT_REQUIRED and never reaches payments`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shifted = openShift(cashier.auth)
            val id = authorized(folio, cashier)
            receipts.closeShift(shifted, cashier).expect(200)

            capture(folio, id, cashier, "300.00").problem(422, "CASHIER_SHIFT_REQUIRED")

            receiptRequestRows(folio) shouldBe 0L
            payments.cardAuthorization(CardAuthorizationId(authorizationOf(id)))?.captureIntentId shouldBe null
        }

    @Test
    fun `a shift closed before the confirmation leaves the payment to allocate`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shift = openShift(cashier.auth)
            val id = authorized(folio, cashier)
            val receipt = capture(folio, id, cashier, "300.00").expect(201).uuid("id")
            receipts.closeShift(shift, cashier).expect(200)

            report(folio, receipt, cashier, "CAPNSU003", "300.00").expect(200)["outcome"].asString() shouldBe "RECORDED"

            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            receipts.receipt(receipt).status shouldBe "UNALLOCATED"
            receipts.paymentsOf(folio) shouldBe emptyList()
        }

    @Test
    fun `a second capture with the first pending is CARD_CAPTURE_IN_PROGRESS`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)
            val first = capture(folio, id, cashier, "300.00").expect(201).uuid("id")

            capture(folio, id, cashier, "100.00").problem(409, "CARD_CAPTURE_IN_PROGRESS")

            receiptRequestRows(folio) shouldBe 1L
            readRequest(folio, id, cashier)["captureReceiptRequestId"].asString() shouldBe first.toString()
        }

    @Test
    fun `a capture through another folio is 404 and stores nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)

            capture(other, id, cashier, "300.00").problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")

            receiptRequestRows(folio) shouldBe 0L
            receiptRequestRows(other) shouldBe 0L
        }
}
