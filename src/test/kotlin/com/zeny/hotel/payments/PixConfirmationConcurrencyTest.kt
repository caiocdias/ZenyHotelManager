package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PixChargeChecks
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
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook e o job na mesma cobrança paga ao mesmo tempo (Review Focus 1 da E02 do M7): duas threads reais, soltas por
 * uma barreira, sem transação externa; as consultas costumam ficar no ar juntas (resposta com atraso) e confirmam pela
 * mesma trava. Um `PaymentSucceeded`, uma entrada de confirmação na trilha, o webhook `204` e nenhum erro no job.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do webhook, da verificação e do apoio
class PixConfirmationConcurrencyTest(
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired payments: PaymentsApi,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val charges = PixChargeTestFixtures(payments, jdbc, clock)
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        charges.parkAllChecks()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `the webhook and the job on the same paid charge publish one PaymentSucceeded and no error`() {
        val charge = charges.sent()
        charges.stubPaid(charge.txid, delayMs = QUERY_DELAY_MS)
        charges.dueAt(charge.intentId)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val (webhook, run) =
            try {
                val webhook =
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status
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
        charges.queries(charge.txid) shouldBeGreaterThanOrEqual 1
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.SUCCEEDED
        charges.succeededPublications(charge.intentId) shouldBe 1
        trails.trail(CONFIRM_ACTION, charge.intentId.value).size shouldBe 1
        charges.discrepancyKinds(charge.intentId) shouldBe emptyList()
        charges.checkRow(charge.intentId).checks shouldBeGreaterThanOrEqual 1
    }

    private companion object {
        const val NO_CONTENT = 204
        const val TIMEOUT_SECONDS = 30L
        const val QUERY_DELAY_MS = 500
        const val CONFIRM_ACTION = "payments.payment-intent.confirm"
    }
}
