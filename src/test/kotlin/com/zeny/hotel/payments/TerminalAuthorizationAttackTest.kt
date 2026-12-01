package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newOrderId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.util.concurrent.Executor

/**
 * Ataques do testador à E23 do M7 (Riscos 1 e 4): resposta do adquirente com cara de PAN (id do pagamento, autorização,
 * divergência tardia) nunca no banco, no log nem na trilha; a order devolvida com outro id que o consultado; o aviso
 * do webhook de uma pré-autorização vencida fora da `late-notice-window`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.tef.enabled=false",
        ],
)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalAuthorizationAttackTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val mockMvc: MockMvc,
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

    private fun noPanAnywhere() =
        listOf(
            "payments.card_authorization",
            "payments.terminal_authorization",
            "payments.card_authorization_report",
            "payments.provider_request",
            "audit.audit_entry",
        ).forEach { support.rowsWithTestPan(it) shouldBe 0 }

    @Test
    fun `a payment id that looks like a card number never reaches the log`(output: CapturedOutput) {
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(TEST_PAN)),
        )

        checks.check(sent.id)

        output.all.shouldNotContain(TEST_PAN)
        noPanAnywhere()
    }

    @Test
    fun `an authorization code that looks like a card number is never stored, logged or trailed`(
        output: CapturedOutput,
    ) {
        val sent = support.sent()
        val body =
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(newPaymentId()))
                .replace("\"authorization_code\":\"a1b2c3\"", "\"authorization_code\":\"$TEST_PAN\"")
        support.stubOrder(sent.orderId, body)

        checks.check(sent.id)

        support.approval(sent.id).authorizationCode?.shouldNotContain(TEST_PAN)
        output.all.shouldNotContain(TEST_PAN)
        support.trailText(sent.id).shouldNotContain(TEST_PAN)
        noPanAnywhere()
    }

    @Test
    fun `a late approval with card data in the answer records one report without the PAN`(output: CapturedOutput) {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        clock.advance(Duration.ofMinutes(4))
        support.stubCancel(sent.orderId, 409)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))

        clock.advance(Duration.ofMinutes(31))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Discrepancy
        clock.advance(Duration.ofMinutes(31))
        checks.check(sent.id)

        support.providerReports(sent.id) shouldBe 1
        support.approval(sent.id).status shouldBe "EXPIRED"
        output.all.shouldNotContain(TEST_PAN)
        noPanAnywhere()
    }

    @Test
    fun `an order answered with another id than the queried one is an unknown outcome and is never approved`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, newOrderId()))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

        support.approval(sent.id).status shouldBe "PENDING"
        support.approval(sent.id).providerPaymentId shouldBe null
    }

    @Test
    fun `a notice of an authorization expired beyond the late notice window queries nothing`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        clock.advance(Duration.ofMinutes(4))
        support.stubCancel(sent.orderId, 409)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        val queries = support.queries(sent.orderId)
        clock.advance(Duration.ofDays(3))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe 204

        support.queries(sent.orderId) shouldBe queries
        support.providerReports(sent.id) shouldBe 0
        support.approval(sent.id).status shouldBe "EXPIRED"
    }
}
