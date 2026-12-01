package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.util.concurrent.Executor

/**
 * A captura Smart POS com o polling desligado (D5 da E26 do M7, RNF-02): o aviso do webhook do terminal antecipa a
 * verificação, que confirma a captura pela consulta; sem aviso, a captura cujo pedido nunca saiu vence com prova depois
 * da validade mais a margem, porque a seleção do job a pega.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false",
            "zeny.payments.smart-pos.polling-enabled=false",
        ],
)
@Suppress("LongParameterList") // os beans do aviso e do apoio
class CardCaptureSmartPosWebhookTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val clock: MutableClock,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)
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
    fun `the webhook notice confirms the capture by the query with polling off`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(authorized.orderId)).status shouldBe NO_CONTENT

        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        support.succeededAmounts(view.intentId) shouldHaveSize 1
        support.authorizations.statusOf(authorized.id) shouldBe "CAPTURED"
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("300.00") to Money.of("200.00"))
        support.authorizations.row(authorized.id).requestedAt shouldBe null

        // O aviso repetido não consulta nem grava de novo.
        val queries = support.authorizations.queries(authorized.orderId)
        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(authorized.orderId)).status shouldBe NO_CONTENT
        support.authorizations.queries(authorized.orderId) shouldBe queries
        payments.cardTransactions(view.intentId) shouldHaveSize 1
    }

    @Test
    fun `without notice a capture never sent expires with proof after the validity and the grace`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.authorizations.parkOthers(authorized.id)
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        val validity = properties.smartPos.intentValidity
        val grace = properties.smartPos.expiryGrace
        val queries = support.authorizations.queries(authorized.orderId)

        clock.advance(validity)
        checks.checkDue()
        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.PENDING
        support.authorizations.queries(authorized.orderId) shouldBe queries

        clock.advance(grace + Duration.ofSeconds(1))
        checks.checkDue()

        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.EXPIRED
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
        support.captures(authorized) shouldBe 0
        clock.advance((validity + grace + Duration.ofSeconds(1)).negated())
    }

    private companion object {
        const val NO_CONTENT = 204
    }
}
