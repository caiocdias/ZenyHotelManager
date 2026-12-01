package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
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
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook e o polling sobre a mesma order capturada (Review Focus 3 da E26 do M7): a trava da intenção dá uma só
 * transação `CAPTURE` e um só `PaymentSucceeded`, e a pré-autorização passa a `CAPTURED` uma vez.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList") // os beans do aviso e do apoio
class CardCaptureSmartPosConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val checks: TerminalAuthorizationChecks,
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
    fun `the webhook and the job on the same captured order record one capture and publish one PaymentSucceeded`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${authorized.orderId}")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(support.capturedOrder(authorized))
                    .withFixedDelay(QUERY_DELAY_MS),
            ),
        )
        support.authorizations.parkOthers(authorized.id)
        support.authorizations.dueAt(authorized.id, Instant.EPOCH)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val (webhook, run) =
            try {
                val webhook =
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(authorized.orderId)).status
                        },
                    )
                val run =
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            checks.checkDue()
                        },
                    )
                webhook.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to run.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }

        webhook shouldBe NO_CONTENT
        run.errors shouldBe 0
        payments.cardTransactions(view.intentId) shouldHaveSize 1
        support.succeededAmounts(view.intentId) shouldHaveSize 1
        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        support.authorizations.statusOf(authorized.id) shouldBe "CAPTURED"
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("300.00") to Money.of("200.00"))
    }

    private companion object {
        const val NO_CONTENT = 204
        const val QUERY_DELAY_MS = 1_000
        const val TIMEOUT_SECONDS = 30L
    }
}
