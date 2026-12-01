package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport
import com.zeny.hotel.payments.CardPaymentsTestSupport
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O reembolso do recebimento de uma caução integrada capturada (D7 da E04 do M7, RF-CTA-15): o capturado é um
 * recebimento de cartão como outro, então o `refundSupport` da intenção de captura decide o caminho. No TEF, o pedido
 * de reembolso integrado (E25) pede a aprovação de superior (`403 APPROVAL_REQUIRED`) e só depois do `card-result` do
 * estorno nasce a linha de reembolso, auditada, com o pagamento original intacto e o saldo refletindo a devolução. No
 * Smart POS (a captura não tem estorno pela order, E26), o `/refund` manual (H14 c) também pede a aprovação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.smart-pos.polling-enabled=false",
        ],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo; um cenário por critério
class CardAuthorizationCaptureRefundTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, listeners)
    private val billing get() = refunds.billing
    private val terminal = CardPaymentsTestSupport(payments, jdbc)
    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    private fun authorizationOf(id: UUID): UUID =
        jdbc
            .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id)
            .query(UUID::class.java)
            .single()

    private fun balanceOf(folio: UUID): String =
        with(billing) { call(GET, "/api/v1/folios/$folio", admin).expect(200)["balance"].asString() }

    /** Uma caução TEF de 500,00 aprovada e capturada em 300,00; devolve a conta e o recebimento registrado. */
    private fun tefCaptured(): Pair<UUID, UUID> =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests",
                    cashier.auth,
                    mapOf("amount" to "500.00", "card" to mapOf("mode" to "TEF")),
                ).expect(201).uuid("id")
            payments.reportCardAuthorizationResult(
                CardAuthorizationId(authorizationOf(id)),
                terminal.approved(amount = "500.00", terminal = "T-01"),
            )
            val receipt =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "300.00"),
                ).expect(201).uuid("id")
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$receipt/card-result",
                cashier.auth,
                mapOf(
                    "terminalId" to "T-01",
                    "nsu" to "CAPREF0001",
                    "amount" to "300.00",
                    "approved" to true,
                ),
            ).expect(200)
            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            folio to receipts.paymentsOf(folio).single().id
        }

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: recusa, aprovação, pedido, estorno e conferência
    fun `the TEF captured payment is refunded through the integrated request with the approval`() {
        val (folio, payment) = tefCaptured()
        balanceOf(folio) shouldBe "-300.00"
        val clerk = refunds.clerk()
        val approver = refunds.approver()

        val required =
            with(billing) { refunds.request(folio, payment, "300.00", clerk.auth).problem(403, "APPROVAL_REQUIRED") }
        refunds.requestRows(folio) shouldBe 0L
        val token = with(billing) { refunds.approve(clerk, required, approver).expect(201)["approvalToken"].asString() }
        val response = refunds.request(folio, payment, "300.00", clerk.auth, token)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val request = with(billing) { response.expect(201).uuid("id") }
        results.refundLines(folio).size shouldBe 0
        balanceOf(folio) shouldBe "-300.00"

        val reported =
            billing.call(
                POST,
                "/api/v1/folios/$folio/refund-requests/$request/card-result",
                clerk.auth,
                mapOf("terminalId" to "T-02", "nsu" to "REFNSU0001", "amount" to "300.00", "approved" to true),
            )
        withClue(reported.getContentAsString(Charsets.UTF_8)) { reported.status shouldBe 200 }
        with(billing) { reported.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"

        val line = results.refundLines(folio).single()
        line.amount shouldBe "300.00"
        line.refundOfId shouldBe payment
        results.view(folio, payment)["amount"].asString() shouldBe "300.00"
        results.view(folio, payment)["refundableAmount"].asString() shouldBe "0.00"
        receipts.paymentsOf(folio).first { it.id == payment }.amount shouldBe "300.00"
        balanceOf(folio) shouldBe "0.00"
        results.auditActions("billing.refund-request.request", request) shouldBe 1L
    }

    private fun orderCreated() {
        val body =
            """{"id":"$ORDER_ID","type":"point","status":"created","capture_mode":"manual",""" +
                """"external_reference":"{{jsonPath request.body '$.external_reference'}}",""" +
                """"total_amount":"{{jsonPath request.body '$.transactions.payments[0].amount'}}",""" +
                """"config":{"point":{"terminal_id":"{{jsonPath request.body '$.config.point.terminal_id'}}"}},""" +
                """"transactions":{"payments":[]}}"""
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(TerminalOperationTestSupport.ORDERS)).willReturn(
                aResponse()
                    .withStatus(201)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
    }

    /** Uma caução Smart POS de 500,00 aprovada e capturada em 300,00; devolve a conta e o recebimento registrado. */
    private fun smartPosCaptured(): Pair<UUID, UUID> =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            orderCreated()
            val body = mapOf("amount" to "500.00", "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))
            val id =
                call(POST, "/api/v1/folios/$folio/card-authorization-requests", cashier.auth, body)
                    .expect(201)
                    .uuid("id")
            val authorizationId = CardAuthorizationId(authorizationOf(id))
            val authorized =
                CardCaptureSmartPosTestSupport.Authorized(
                    authorizationId,
                    ORDER_ID,
                    support.authorizations.reference(authorizationId),
                    newPaymentId(),
                )
            support.authorizations.stubOrder(
                ORDER_ID,
                authorizedOrder(
                    authorized.reference,
                    ORDER_ID,
                    amount = "500.00",
                    payment = authorizedPayment(authorized.paymentId, amount = "500.00"),
                ),
            )
            checks.check(authorizationId) shouldBe TerminalCheckOutcome.Confirmed
            support.stubCapture(authorized, 200, support.capturedOrder(authorized))
            val receipt =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "300.00"),
                ).expect(201).uuid("id")
            support.authorizations.stubOrder(ORDER_ID, support.capturedOrder(authorized))
            checks.check(authorizationId) shouldBe TerminalCheckOutcome.Confirmed
            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            folio to receipts.paymentsOf(folio).single().id
        }

    @Test
    fun `the Smart POS captured payment is refunded manually and only with the approval`() {
        val (folio, payment) = smartPosCaptured()
        val clerk = refunds.clerk()
        val approver = refunds.approver()
        val path = "/api/v1/folios/$folio/payments/$payment/refund"
        val body = mapOf("amount" to "300.00", "reason" to "Hóspede desistiu")

        val required = with(billing) { call(POST, path, clerk.auth, body).problem(403, "APPROVAL_REQUIRED") }
        refunds.refundRows(payment) shouldBe 0L
        results.refundLines(folio).size shouldBe 0
        val token = with(billing) { refunds.approve(clerk, required, approver).expect(201)["approvalToken"].asString() }

        val response = billing.call(POST, path, clerk.auth, body, approvalToken = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val line = results.refundLines(folio).single()
        line.amount shouldBe "300.00"
        line.refundOfId shouldBe payment
        receipts.paymentsOf(folio).first { it.id == payment }.amount shouldBe "300.00"
        balanceOf(folio) shouldBe "0.00"
        results.auditActions("billing.payment.refund", line.id) shouldBe 1L
    }

    private companion object {
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
    }
}
