package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalCheckTestSupport
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.payments.terminalWebhook
import com.zeny.hotel.payments.terminalWebhookBody
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Executor

/**
 * O Smart POS na conta de ponta a ponta pelo webhook (D1 e D4 da E22 do M7): o pedido de recebimento cria a order no
 * `FAKE_PSP`; o aviso autenticado com o id da order dispara a consulta, que confirma a intenção; o `billing` registra o
 * pagamento uma única vez, no turno de quem pediu (H4), com `card.mode = SMART_POS`, o apelido como `terminalId`, o
 * provedor como `acquirer` e `verification = PROVIDER_CONFIRMED`; `requestStatus` e `held` só na leitura do pedido.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class SmartPosReceiptWebhookTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired jsonMapper: JsonMapper,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val terminals = TerminalCheckTestSupport(payments, jdbc, clock)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    @Suppress("LongMethod") // o pagamento, as referências, as duas leituras e o aviso repetido
    fun `the webhook of an approved order records the payment once in the shift with PROVIDER_CONFIRMED`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment()))

            mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(requested.orderId)).status shouldBe 204

            awaitListener(requested.intentId.value) shouldBe "COMPLETED"
            val payment = paymentsOf(folio).single()
            payment.method shouldBe "CREDIT_CARD"
            payment.amount shouldBe AMOUNT
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            payment.intentId shouldBe requested.intentId.value
            receipt(requested.id).status shouldBe "RECORDED"
            jdbc
                .sql(
                    "SELECT nsu, authorization_code, card_brand, card_last4 FROM billing.payment WHERE id = :id",
                ).param("id", payment.id)
                .query { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) }
                .single() shouldBe listOf(null, "A1B2C3", "MASTER", "4321")
            with(billing) {
                val paid = call(GET, "/api/v1/folios/$folio/payments/${payment.id}", cashier.auth).expect(OK)["card"]
                paid["mode"].asString() shouldBe "SMART_POS"
                paid["terminalId"].asString() shouldBe "POS-1"
                paid["acquirer"].asString() shouldBe "FAKE_PSP"
                paid["verification"].asString() shouldBe "PROVIDER_CONFIRMED"
                paid["chargeStatus"].asString() shouldBe "SUCCEEDED"
                paid["requestStatus"].isNull shouldBe true
                paid["held"].isNull shouldBe true
                val listed = call(GET, "/api/v1/folios/$folio/payments", cashier.auth).expect(OK)
                listed["items"][0]["card"]["verification"].asString() shouldBe "PROVIDER_CONFIRMED"
                val read =
                    call(GET, "/api/v1/folios/$folio/receipt-requests/${requested.id}", cashier.auth).expect(OK)
                read["status"].asString() shouldBe "RECORDED"
                read["card"]["verification"].asString() shouldBe "PROVIDER_CONFIRMED"
                read["card"]["chargeStatus"].asString() shouldBe "SUCCEEDED"
                read["card"]["requestStatus"].asString() shouldBe "SENT"
                read["card"]["held"].asBoolean() shouldBe false
            }

            mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(requested.orderId)).status shouldBe 204

            terminals.publications(requested.intentId) shouldBe 1
            paymentsOfIntent(requested.intentId.value) shouldBe 1L
        }

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
    }
}
