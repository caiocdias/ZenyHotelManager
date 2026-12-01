package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.payments.withTef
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
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O reembolso manual de um recebimento integrado (D5 da E03 do M7, H14 c): o Pix de um provedor com conexão só é
 * devolvido pelo pedido integrado (`422 REFUND_REQUIRES_PROVIDER`), também com pedido em andamento; com o provedor
 * desligado, o dinheiro (`MANUAL`) passa como antes; o cartão TEF segue a mesma regra desde a E25 (`422` com o TEF
 * ligado, aceito com ele desligado).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties = ["zeny.payments.pix-provider=FAKE_PSP", CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS],
)
@Suppress("LongParameterList") // os beans do apoio
class IntegratedManualRefundTest(
    @Autowired private val job: TerminalChecksJob,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val billing get() = refunds.billing
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun manual(
        folio: UUID,
        payment: UUID,
        who: RefundRequestFixtures.Requester,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/payments/$payment/refund",
            who.auth,
            mapOf("amount" to "10.00", "reason" to "Devolvido fora"),
        )

    @Test
    fun `an integrated Pix without a request in progress is refused and points to the refund requests`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()

        val response = manual(folio, payment, manager)

        val problem = with(billing) { response.problem(422, "REFUND_REQUIRES_PROVIDER") }
        problem["detail"].asString().contains("/refund-requests") shouldBe true
        refunds.refundRows(payment) shouldBe 0L
        refunds.puts() shouldBe 0
    }

    @Test
    fun `an integrated Pix with a request in progress is refused`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        refunds.request(folio, payment, "20.00", manager.auth).status shouldBe 201

        with(billing) { manual(folio, payment, manager).problem(422, "REFUND_REQUIRES_PROVIDER") }
    }

    @Test
    fun `a Pix whose provider is switched off is refunded manually as before`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        jdbc.resetFakePspSettings()

        val response = manual(folio, payment, manager)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
    }

    @Test
    fun `a cash payment is refunded manually as before`() {
        val folio = billing.openFolio()
        val manager = refunds.manager()
        val payer = receipts.cashier()
        billing.openShift(payer.auth)
        val payment =
            with(billing) {
                call(POST, "/api/v1/folios/$folio/payments", payer.auth, mapOf("method" to "CASH", "amount" to "20.00"))
                    .expect(201)
                    .uuid("id")
            }

        val response = manual(folio, payment, manager)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
    }

    private fun tefPayment(): Pair<UUID, UUID> {
        val folio = billing.openFolio()
        val payer = receipts.cashier()
        billing.openShift(payer.auth)
        val request =
            with(billing) {
                call(
                    POST,
                    "/api/v1/folios/$folio/receipt-requests",
                    payer.auth,
                    mapOf(
                        "method" to "CREDIT_CARD",
                        "amount" to ReceiptRequestFixtures.AMOUNT,
                        "card" to mapOf("mode" to "TEF"),
                    ),
                ).expect(201).uuid("id")
            }
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$request/card-result",
                payer.auth,
                mapOf(
                    "terminalId" to "T-01",
                    "nsu" to (1..14).map { ('A'..'Z').random() }.joinToString(""),
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "approved" to true,
                ),
            ).expect(200)
        }
        receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
        return folio to receipts.paymentsOf(folio).single().id
    }

    @Test
    fun `a TEF card payment is refused for the manual refund and points to the refund requests`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()

        val problem = with(billing) { manual(folio, payment, manager).problem(422, "REFUND_REQUIRES_PROVIDER") }

        problem["detail"].asString().contains("/refund-requests") shouldBe true
        refunds.refundRows(payment) shouldBe 0L
    }

    @Test
    fun `a TEF card payment is refunded manually when the TEF is switched off`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()

        val response = properties.withTef(false) { manual(folio, payment, manager) }

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
    }

    @Test
    fun `an integrated refund request of a TEF card payment with the TEF switched off is refused`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()

        properties.withTef(false) {
            with(billing) {
                refunds
                    .request(folio, payment, ReceiptRequestFixtures.AMOUNT, manager.auth)
                    .problem(422, "PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")
            }
        }
        refunds.requestRows(folio) shouldBe 0L
    }

    @Test
    fun `a Smart POS card payment is refused for the manual refund and points to the refund requests`() {
        val paid = SmartPosRefundFixtures(receipts, SmartPosReceiptFixtures(receipts, jdbc), job, jdbc).paid()
        val manager = refunds.manager()

        val problem =
            with(billing) { manual(paid.folio, paid.payment, manager).problem(422, "REFUND_REQUIRES_PROVIDER") }

        problem["detail"].asString().contains("/refund-requests") shouldBe true
        refunds.refundRows(paid.payment) shouldBe 0L
    }
}
