package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.ProviderApproval
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalAuthorizationOutcomes
import com.zeny.hotel.payments.application.TerminalPayment
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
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
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook, o job e o vencimento sobre a mesma pré-autorização ao mesmo tempo (Review Focus 3 da E23 do M7): duas
 * threads reais, soltas por uma barreira, sem transação externa. O webhook e o job que veem a mesma order `AUTHORIZED`
 * dão uma transição só e nenhuma divergência; o vencimento concorrente com a aprovação deixa ou `AUTHORIZED` ou
 * `EXPIRED` com uma divergência, nunca as duas coisas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.tef.enabled=false",
        ],
)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalAuthorizationConcurrencyTest(
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val outcomes: TerminalAuthorizationOutcomes,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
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
    fun `the webhook and the job on the same authorized order make one transition and no discrepancy`() {
        val sent = support.sent()
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${sent.orderId}")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(authorizedOrder(sent.reference, sent.orderId))
                    .withFixedDelay(QUERY_DELAY_MS),
            ),
        )
        support.parkOthers(sent.id)
        support.dueAt(sent.id, clock.instant())
        val (webhook, run) =
            race(
                { mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status },
                { checks.checkDue() },
            )

        webhook shouldBe NO_CONTENT
        run.errors shouldBe 0
        run.queryFailed shouldBe 0
        support.queries(sent.orderId) shouldBeGreaterThanOrEqualTo 1
        support.approval(sent.id).status shouldBe "AUTHORIZED"
        support.providerReports(sent.id) shouldBe 0
        support.cancelRows(sent.id) shouldBe emptyList()
    }

    @Test
    fun `an approval racing the expiry leaves AUTHORIZED or EXPIRED with one discrepancy, never both`() {
        val payment =
            TerminalPayment(
                TerminalCheckTestSupport.newPaymentId(),
                Money.of("50.00"),
                "MASTER",
                "4321",
                "A1B2C3",
                clock.instant(),
            )
        var authorized = 0
        var expired = 0
        repeat(ROUNDS) { round ->
            withClue("round $round") {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                clock.advance(Duration.ofMinutes(4))
                val (approval, expiry) =
                    race(
                        { outcomes.approve(sent.id, TerminalOperationTestSupport.ALIAS, payment) },
                        { outcomes.expire(sent.id, ExpiryProof.NotPaid) },
                    )

                val status = support.approval(sent.id).status
                val reports = support.providerReports(sent.id)
                if (status == "AUTHORIZED") {
                    authorized++
                    approval shouldBe ProviderApproval.AUTHORIZED
                    expiry shouldBe false
                    reports shouldBe 0
                    support.cancelRows(sent.id) shouldBe emptyList()
                } else {
                    expired++
                    status shouldBe "EXPIRED"
                    expiry shouldBe true
                    approval shouldBe ProviderApproval.DISCREPANCY
                    reports shouldBe 1
                }
                support.approval(sent.id).providerPaymentId.let { (it != null) shouldBe (status == "AUTHORIZED") }
            }
        }
        (authorized + expired) shouldBe ROUNDS
    }

    private fun <A, B> race(
        first: () -> A,
        second: () -> B,
    ): Pair<A, B> {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        return try {
            val a =
                pool.submit(
                    Callable {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        first()
                    },
                )
            val b =
                pool.submit(
                    Callable {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        second()
                    },
                )
            a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to b.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val NO_CONTENT = 204
        const val TIMEOUT_SECONDS = 30L
        const val QUERY_DELAY_MS = 500
        const val ROUNDS = 8
    }
}
