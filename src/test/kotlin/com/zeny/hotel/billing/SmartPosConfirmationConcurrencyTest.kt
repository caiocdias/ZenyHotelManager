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
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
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
import io.kotest.matchers.collections.shouldBeOneOf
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
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook e o polling ao mesmo tempo na mesma operação aprovada (Review Focus 1 da E22 do M7): com uma barreira, o
 * aviso (verificação síncrona) e a verificação do job sobre a mesma intenção dão um único pagamento na conta, um
 * único `PaymentSucceeded` e nenhum `500`, em várias rodadas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class SmartPosConfirmationConcurrencyTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val checks: TerminalOperationChecks,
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
    fun `the webhook and the polling on the same approved order record one payment and one event`(): Unit =
        with(receipts) {
            val cashier = cashier()
            billing.openShift(cashier.auth)
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val requested = smartPos.request(folio, cashier)
                    smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment()))
                    val barrier = CyclicBarrier(2)
                    val pool = Executors.newFixedThreadPool(2)
                    val (webhook, polling) =
                        try {
                            val notice =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        mockMvc.terminalWebhook(
                                            FAKE_PSP,
                                            secret,
                                            terminalWebhookBody(requested.orderId),
                                        )
                                    },
                                )
                            val check =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        checks.check(requested.intentId)
                                    },
                                )
                            notice.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to
                                check.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        } finally {
                            pool.shutdownNow()
                        }

                    webhook.status shouldBe NO_CONTENT
                    polling shouldBeOneOf listOf(TerminalCheckOutcome.Confirmed, TerminalCheckOutcome.AlreadyConfirmed)
                    awaitListener(requested.intentId.value) shouldBe "COMPLETED"
                    terminals.publications(requested.intentId) shouldBe 1
                    paymentsOf(folio).size shouldBe 1
                    terminals.cardTransactions(requested.intentId).size shouldBe 1
                    receipt(requested.id).status shouldBe "RECORDED"
                }
            }
        }

    private companion object {
        const val ROUNDS = 3
        const val NO_CONTENT = ReceiptRequestFixtures.NO_CONTENT
        const val TIMEOUT_SECONDS = 30L
    }
}
