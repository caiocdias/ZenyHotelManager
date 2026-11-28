package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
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
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook do terminal e o job na mesma operação aprovada ao mesmo tempo (Review Focus 1 da E22 do M7, no `payments`):
 * duas threads reais, soltas por uma barreira, sem transação externa; as consultas costumam ficar no ar juntas
 * (resposta com atraso) e confirmam pela mesma trava. Uma venda, um `PaymentSucceeded`, o webhook `204` e nenhum erro
 * no job.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalWebhookConcurrencyTest(
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = TerminalCheckTestSupport(payments, jdbc, clock)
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
    fun `the webhook and the job on the same approved operation record one sale and publish one PaymentSucceeded`() {
        val sent = support.sent()
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${sent.orderId}")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(order(sent.orderId, sent.reference, "processed", payment()))
                    .withFixedDelay(QUERY_DELAY_MS),
            ),
        )
        support.parkOthers(sent.intentId)
        support.dueNow(sent.intentId)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val (webhook, run) =
            try {
                val webhook =
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status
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
        run.queryFailed shouldBe 0
        // As duas consultas costumam ficar no ar juntas, mas a ordem das threads não é garantida.
        support.queries(sent.orderId) shouldBeGreaterThanOrEqual 1
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.publications(sent.intentId) shouldBe 1
        support.cardTransactions(sent.intentId).size shouldBe 1
        support.discrepancyKinds(sent.intentId) shouldBe emptyList()
        support.row(sent.intentId).checks shouldBeGreaterThanOrEqual 1
    }

    private companion object {
        const val NO_CONTENT = 204
        const val TIMEOUT_SECONDS = 30L
        const val QUERY_DELAY_MS = 500
    }
}
