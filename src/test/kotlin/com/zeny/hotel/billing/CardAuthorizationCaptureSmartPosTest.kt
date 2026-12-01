package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.payments.terminalWebhook
import com.zeny.hotel.payments.terminalWebhookBody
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
 * A captura da caução integrada Smart POS pela conta (D4 da E04 do M7), contra o `FAKE_PSP`: o pedido de recebimento
 * da captura mostra `card.mode = SMART_POS` (o modo vem da intenção, que não tem operação de terminal), a captura sai
 * só depois da transação, a verificação e o webhook do terminal confirmam a mesma captura e o pagamento nasce uma só
 * vez; o `card-result` nesse pedido é `409 RECEIPT_REQUEST_NOT_TEF`.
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
@Suppress("LongParameterList") // os beans do fluxo
class CardAuthorizationCaptureSmartPosTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FakePspIntegrationTest.FAKE_PSP)
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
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
                    .withStatus(CREATED)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
    }

    /** Uma caução Smart POS de 500,00 pedida pela API e aprovada pela verificação. */
    private fun authorized(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): Pair<UUID, CardCaptureSmartPosTestSupport.Authorized> =
        with(billing) {
            orderCreated()
            val body = mapOf("amount" to "500.00", "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))
            val response = call(POST, "/api/v1/folios/$folio/card-authorization-requests", operator.auth, body)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val id = response.expect(CREATED).uuid("id")
            val authorizationId =
                CardAuthorizationId(
                    jdbc
                        .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
                        .param("id", id)
                        .query(UUID::class.java)
                        .single(),
                )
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
            id to authorized
        }

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: capturar, enviar, confirmar duas vezes e ler
    fun `a partial Smart POS capture is sent after the transaction and confirmed once by webhook and poll`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shift = openShift(cashier.auth)
            val (id, authorized) = authorized(folio, cashier)
            support.stubCapture(authorized, 200, support.capturedOrder(authorized))

            val response =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "300.00"),
                )

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val created = response.expect(CREATED)
            val receipt = created.uuid("id")
            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["card"]["mode"].asString() shouldBe "SMART_POS"
            created["card"]["requestStatus"].isNull shouldBe true
            created["card"]["held"].isNull shouldBe true
            support.captures(authorized) shouldBe 1
            receipts.paymentsOf(folio) shouldBe emptyList()

            support.authorizations.stubOrder(ORDER_ID, support.capturedOrder(authorized))
            mockMvc
                .terminalWebhook(FakePspIntegrationTest.FAKE_PSP, secret, terminalWebhookBody(ORDER_ID))
                .status shouldBe NO_CONTENT
            checks.check(authorized.id) shouldBe TerminalCheckOutcome.NotApplicable
            mockMvc
                .terminalWebhook(FakePspIntegrationTest.FAKE_PSP, secret, terminalWebhookBody(ORDER_ID))
                .status shouldBe NO_CONTENT

            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            receipts.receipt(receipt).status shouldBe "RECORDED"
            val payment = receipts.paymentsOf(folio).single()
            payment.amount shouldBe "300.00"
            payment.method shouldBe "CREDIT_CARD"
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            val read = call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", cashier.auth).expect(200)
            read["status"].asString() shouldBe "CAPTURED"
            read["capturedAmount"].asString() shouldBe "300.00"
            read["releasedAmount"].asString() shouldBe "200.00"
            read["captureReceiptRequestId"].asString() shouldBe receipt.toString()
            val receiptRead = call(GET, "/api/v1/folios/$folio/receipt-requests/$receipt", cashier.auth).expect(200)
            receiptRead["card"]["mode"].asString() shouldBe "SMART_POS"
            receiptRead["card"]["verification"].asString() shouldBe "PROVIDER_CONFIRMED"
        }

    @Test
    fun `the card-result of a Smart POS capture is RECEIPT_REQUEST_NOT_TEF and reports nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val (id, authorized) = authorized(folio, cashier)
            support.stubCapture(authorized, 200, support.capturedOrder(authorized))
            val receipt =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "300.00"),
                ).expect(CREATED).uuid("id")

            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$receipt/card-result",
                cashier.auth,
                mapOf(
                    "terminalId" to "T-01",
                    "nsu" to "NSU000999",
                    "amount" to "300.00",
                    "approved" to true,
                ),
            ).problem(409, "RECEIPT_REQUEST_NOT_TEF")

            payments.cardTransactions(
                com.zeny.hotel.payments
                    .PaymentIntentId(receipts.intentOf(receipt)),
            ) shouldBe
                emptyList()
        }

    private companion object {
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val CREATED = 201
        const val NO_CONTENT = 204
    }
}
