package com.zeny.hotel.endofday

import com.zeny.hotel.billing.ReceiptRequestFixtures
import com.zeny.hotel.billing.RefundRequestFixtures
import com.zeny.hotel.billing.RefundResultFixtures
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.EndOfDayIntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * A confirmação da devolução Pix concorrente ao avanço da data operacional (Task 3 da E17 do M7, RF-FEC-05): o
 * registro da linha de reembolso pelo `RefundRequestListeners` (sem o proxy assíncrono) carimba a data pelo
 * `BillingOperations.stamp()`, que trava a data em `FOR SHARE` até o commit. A `businessDate` da linha é a data vigente
 * no commit dela, nunca uma data já fechada: o avanço espera o registro em curso (que fica na data velha), e o
 * registro que chega à data depois do avanço carimba a data nova. As duas ordens são forçadas (`pg_blocking_pids`),
 * mais rodadas com barreira.
 *
 * Banco isolado porque avança a data (direto pela `HotelApi`, sem execução de fechamento); toda transação das threads
 * tem `lock_timeout` e o `finally` chama [EndOfDayTestRuns.settle].
 */
@EndOfDayIntegrationTest
@Import(EndOfDayTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class RefundRequestBusinessDateConcurrencyTest(
    @Autowired private val hotel: HotelApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val context: ApplicationContext,
    @Autowired transactionManager: PlatformTransactionManager,
    @Autowired iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired receiptListener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired refundListeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val iamSupport = iam
    private val transactions = TransactionTemplate(transactionManager)
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, receiptListener)
    private val results =
        RefundResultFixtures(RefundRequestFixtures(iam, jdbc, receipts), jdbc, provider, refundListeners)
    private val refunds get() = results.refunds
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iamSupport.enableFakePsp()
        secret = iamSupport.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a confirmation in flight holds the advance and the refund stays on the old date`() {
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val (folio, payment) = refunds.paidPix(secret)
            val request = results.ask(folio, payment, "40.00", refunds.manager())
            val event = results.refundedEventOf(request)
            val current = hotel.currentBusinessDate()

            val (holder, confirmation) = holding(pool, release) { results.listeners.on(event) }
            val advance = pool.submit(Callable { advance(current) })
            awaitBlockedBy(holder.pid, advance)
            release.countDown()

            confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe Unit
            advance.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe current.plusDays(1)
            results.row(request).status shouldBe "RECORDED"
            businessDateOf(results.refundLines(folio).single().id) shouldBe current
            hotel.currentBusinessDate() shouldBe current.plusDays(1)
        } finally {
            release.countDown()
            pool.shutdownNow()
            EndOfDayTestRuns.settle(context)
        }
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a confirmation that reaches the date after the advance stamps the new date`() {
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val (folio, payment) = refunds.paidPix(secret)
            val request = results.ask(folio, payment, "40.00", refunds.manager())
            val event = results.refundedEventOf(request)
            val current = hotel.currentBusinessDate()

            // Uma sessão segura a conta: a confirmação trava o pedido e o turno e espera a conta, ainda sem a data.
            val (holder, _) =
                holding(pool, release) {
                    jdbc
                        .sql("SELECT id FROM billing.folio WHERE id = :id FOR UPDATE")
                        .param("id", folio)
                        .query(UUID::class.java)
                        .single()
                }
            val confirmation = pool.submit(Callable { results.listeners.on(event) })
            awaitBlockedBy(holder.pid, confirmation)
            advance(current) shouldBe current.plusDays(1)
            release.countDown()

            confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe Unit
            results.row(request).status shouldBe "RECORDED"
            businessDateOf(results.refundLines(folio).single().id) shouldBe current.plusDays(1)
        } finally {
            release.countDown()
            pool.shutdownNow()
            EndOfDayTestRuns.settle(context)
        }
    }

    @Test
    @Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a confirmation racing the advance is stamped with the old or the new date, never a closed one`() {
        repeat(ROUNDS) { round ->
            withClue("rodada $round") {
                val (folio, payment) = refunds.paidPix(secret)
                val request = results.ask(folio, payment, "40.00", refunds.manager())
                val event = results.refundedEventOf(request)
                val current = hotel.currentBusinessDate()
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val confirmation =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                results.listeners.on(event)
                            },
                        )
                    val advance =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                advance(current)
                            },
                        )
                    confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe Unit
                    advance.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe current.plusDays(1)
                } finally {
                    pool.shutdownNow()
                    EndOfDayTestRuns.settle(context)
                }
                results.row(request).status shouldBe "RECORDED"
                businessDateOf(results.refundLines(folio).single().id) shouldBeIn listOf(current, current.plusDays(1))
            }
        }
    }

    private fun advance(current: LocalDate): LocalDate? =
        transactions.execute {
            jdbc.sql("SET LOCAL lock_timeout = '$LOCK_TIMEOUT'").update()
            hotel.advanceBusinessDate(current).current
        }

    private fun businessDateOf(payment: UUID): LocalDate =
        jdbc
            .sql("SELECT business_date FROM billing.payment WHERE id = :id")
            .param("id", payment)
            .query(LocalDate::class.java)
            .single()

    /** A sessão que segura as travas de [work] até [release]: o pid dela. */
    private class Holder(
        val pid: Int,
    )

    /** Roda [work] numa transação de [pool] e a segura aberta (com as travas) até [release]. */
    private fun <T> holding(
        pool: ExecutorService,
        release: CountDownLatch,
        work: () -> T,
    ): Pair<Holder, Future<T>> {
        val ready = CompletableFuture<Int>()
        val done =
            pool.submit(
                Callable {
                    try {
                        transactions.execute {
                            jdbc.sql("SET LOCAL lock_timeout = '$LOCK_TIMEOUT'").update()
                            val result = work()
                            ready.complete(jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single())
                            release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
                            result
                        }
                    } catch (failure: Throwable) {
                        ready.completeExceptionally(failure)
                        throw failure
                    }
                },
            )
        return Holder(ready.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)) to done
    }

    /** Espera alguma sessão esperar uma trava da sessão [holder] (`pg_blocking_pids`), com [waiting] ainda no ar. */
    private fun awaitBlockedBy(
        holder: Int,
        waiting: Future<*>,
    ) {
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until {
            withClue("terminou sem esperar a trava da sessão $holder") { waiting.isDone shouldBe false }
            jdbc
                .sql(
                    "SELECT count(*) FROM pg_stat_activity " +
                        "WHERE datname = current_database() AND :holder = ANY (pg_blocking_pids(pid))",
                ).param("holder", holder)
                .query(Int::class.java)
                .single() > 0
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = ReceiptRequestFixtures.TIMEOUT_SECONDS
        const val LOCK_TIMEOUT = "15s"
        const val ROUNDS = 3
    }
}
