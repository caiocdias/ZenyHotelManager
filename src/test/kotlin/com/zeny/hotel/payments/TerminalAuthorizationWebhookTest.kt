package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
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
 * O webhook do terminal como gatilho autenticado da verificação da pré-autorização Smart POS (D10 e Review Focus 6 da
 * E23 do M7): com o segredo certo, `204`, e a verificação (síncrona no teste) consulta a order no `FAKE_PSP` e aprova a
 * pré-autorização; o aviso de order desconhecida ou de outro provedor não tem efeito; a credencial de outro provedor é
 * `403` antes de marcar qualquer pré-autorização; a pré-autorização segura não é consultada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.tef.enabled=false",
        ],
)
@Suppress("LongParameterList") // os beans do aviso e do apoio
class TerminalAuthorizationWebhookTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val clock: MutableClock,
    @Autowired private val checks: TerminalAuthorizationChecks,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = TerminalAuthorizationTestSupport(payments, jdbc)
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
    fun `the right secret answers 204 and the check authorizes the order once`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))

        val response = mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId))

        response.status shouldBe NO_CONTENT
        response.contentAsString shouldBe ""
        support.approval(sent.id).status shouldBe "AUTHORIZED"
        support.queries(sent.orderId) shouldBe 1
        support.row(sent.id).requestedAt shouldBe null
        support.row(sent.id).checks shouldBe 1

        // O aviso repetido de uma pré-autorização aprovada não consulta nem muda nada.
        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT
        support.queries(sent.orderId) shouldBe 1
        support.providerReports(sent.id) shouldBe 0
    }

    @Test
    fun `a pending order leaves the authorization pending and the notice answered`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.approval(sent.id).status shouldBe "PENDING"
        support.queries(sent.orderId) shouldBe 1
        support.row(sent.id).requestedAt shouldBe null
    }

    @Test
    fun `an unknown order or one of another provider has no effect`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        val otherSecret = iam.generateWebhookSecret(TEST_PSP)
        val unknown = TerminalCheckTestSupport.newOrderId()

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(unknown)).status shouldBe NO_CONTENT
        mockMvc.terminalWebhook(TEST_PSP, otherSecret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.queries(sent.orderId) shouldBe 0
        support.queries(unknown) shouldBe 0
        support.approval(sent.id).status shouldBe "PENDING"
        support.row(sent.id).requestedAt shouldBe null
    }

    @Test
    fun `the credential of another provider is 403 before anything is marked`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        val otherSecret = iam.generateWebhookSecret(TEST_PSP)

        mockMvc.terminalWebhook(FAKE_PSP, otherSecret, terminalWebhookBody(sent.orderId)).status shouldBe FORBIDDEN
        mockMvc.terminalWebhook(TEST_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe FORBIDDEN

        support.queries(sent.orderId) shouldBe 0
        support.approval(sent.id).status shouldBe "PENDING"
        support.row(sent.id).requestedAt shouldBe null
        support.row(sent.id).checks shouldBe 0
    }

    @Test
    fun `a notice of a held authorization is 204 with no query and nothing marked`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId, amount = "51.00"))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)
        val queries = support.queries(sent.orderId)

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.queries(sent.orderId) shouldBe queries
        support.row(sent.id).requestedAt shouldBe null
        support.approval(sent.id).status shouldBe "PENDING"
    }

    @Test
    fun `a notice of an expired authorization inside the late notice window queries and finds the approval`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        clock.advance(Duration.ofMinutes(4))
        support.stubCancel(sent.orderId, 409)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.approval(sent.id).status shouldBe "EXPIRED"
        support.providerReports(sent.id) shouldBe 1
    }

    private companion object {
        const val NO_CONTENT = 204
        const val FORBIDDEN = 403
    }
}
