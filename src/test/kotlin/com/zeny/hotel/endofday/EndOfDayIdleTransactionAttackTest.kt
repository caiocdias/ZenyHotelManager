package com.zeny.hotel.endofday

import com.zaxxer.hikari.HikariDataSource
import com.zeny.hotel.endofday.application.EndOfDayEngine
import com.zeny.hotel.endofday.application.EndOfDayExecution
import com.zeny.hotel.endofday.application.EndOfDayIssues
import com.zeny.hotel.endofday.application.EndOfDayItems
import com.zeny.hotel.endofday.application.EndOfDayRunTransitions
import com.zeny.hotel.endofday.application.EndOfDayStepContext
import com.zeny.hotel.endofday.application.EndOfDayStepHandler
import com.zeny.hotel.endofday.application.EndOfDayStepOutcome
import com.zeny.hotel.endofday.application.EndOfDayStepRegistry
import com.zeny.hotel.endofday.domain.EndOfDayRun
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.endofday.domain.RunStatus
import com.zeny.hotel.endofday.domain.RunTrigger
import com.zeny.hotel.endofday.domain.StepSlot
import com.zeny.hotel.endofday.domain.StepStart
import com.zeny.hotel.endofday.domain.StepStatus
import com.zeny.hotel.endofday.infrastructure.EndOfDayIssueRepository
import com.zeny.hotel.endofday.infrastructure.EndOfDayRunMetrics
import com.zeny.hotel.endofday.infrastructure.EndOfDayRunRepository
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.notifications.NotificationsApi
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.RealtimePublisher
import com.zeny.hotel.testsupport.EndOfDayIntegrationTest
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor
import net.javacrumbs.shedlock.core.SimpleLock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.AutowireCapableBeanFactory
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Optional
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Ataque do testador à E20 do M8 (`Riscos:` concorrência): o teto de 30 min da transação de uma etapa do fechamento
 * na nova tentativa, pelo motor real, sem vazar para a transação do item (`REQUIRES_NEW`), para outra conexão do pool
 * nem para a sessão depois de uma conclusão recusada, e sem mexer no `lock_timeout` de 10 s. Um controle mostra que o
 * mesmo arranjo (limite de fora encurtado + item demorado) derruba a transação de fora quando ela não passa pela
 * transição: é o que torna os testes de conclusão capazes de falhar sem a correção.
 *
 * No banco isolado, como o [EndOfDayIdleTransactionTest]: execuções 63 anos à frente da data operacional.
 */
@EndOfDayIntegrationTest
@Import(EndOfDayProductionStepsExcluded::class)
@Suppress("LongParameterList") // os repositórios e os apoios de transação, JDBC, auditoria e relógio
class EndOfDayIdleTransactionAttackTest(
    @Autowired private val runs: EndOfDayRunRepository,
    @Autowired private val issues: EndOfDayIssueRepository,
    @Autowired private val hotelApi: HotelApi,
    @Autowired private val tx: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val dataSource: DataSource,
    @Autowired private val items: EndOfDayItems,
    @Autowired private val audit: AuditContext,
    @Autowired private val clock: Clock,
    @Autowired private val realtime: RealtimePublisher,
    @Autowired private val beanFactory: AutowireCapableBeanFactory,
    @Autowired private val notifications: NotificationsApi,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val other = Executors.newSingleThreadExecutor()

    @AfterEach
    fun shutdown() {
        executor.shutdownNow()
        other.shutdownNow()
    }

    private class FakeStep(
        private val body: (EndOfDayStepContext) -> EndOfDayStepOutcome = { EndOfDayStepOutcome.DONE },
    ) : EndOfDayStepHandler {
        override val name: String = "fake-idle-attack"
        override val position: Int = 10

        override fun execute(context: EndOfDayStepContext) = body(context)
    }

    private fun farDate(days: Long): LocalDate = hotelApi.currentBusinessDate().plusYears(FAR_YEARS).plusDays(days)

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun created(
        date: LocalDate,
        step: EndOfDayStepHandler,
    ): EndOfDayRun =
        tx
            .execute {
                runs.save(
                    EndOfDayRun.start(
                        date,
                        RunTrigger.AUTOMATIC,
                        null,
                        listOf(StepSlot(step.name, step.position)),
                        now(),
                    ),
                )
            }.shouldNotBeNull()

    private fun transitionsFor(step: EndOfDayStepHandler): EndOfDayRunTransitions =
        beanFactory.initializeBean(
            EndOfDayRunTransitions(
                runs,
                EndOfDayIssues(issues, notifications, clock),
                EndOfDayStepRegistry(listOf(step)),
                audit,
                clock,
                realtime,
            ),
            "endOfDayRunTransitionsUnderAttack",
        ) as EndOfDayRunTransitions

    private fun started(
        date: LocalDate,
        step: EndOfDayStepHandler = FakeStep(),
    ): Pair<EndOfDayRunTransitions, EndOfDayRun> {
        val run = created(date, step)
        val transitions = transitionsFor(step)
        transitions.begin(run.id) shouldBe StepStart(step.name, 1)
        return transitions to run
    }

    private fun stepOf(id: EndOfDayRunId) =
        tx.execute {
            runs
                .lockForUpdate(id)
                .shouldNotBeNull()
                .steps
                .single()
        }

    private fun backendPid(): Int = jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single()

    private fun show(setting: String): String = jdbc.sql("SHOW $setting").query(String::class.java).single()

    /** O limite da sessão [pid] já devolvida ao pool (o mesmo método do [EndOfDayIdleTransactionTest]). */
    private fun pooledIdleLimit(pid: Int): String {
        val poolSize = dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize
        val held = mutableListOf<Connection>()
        try {
            repeat(poolSize) {
                val connection = dataSource.connection
                held += connection
                if (connection.single("SELECT pg_backend_pid()").toInt() == pid) {
                    return connection.single("SHOW idle_in_transaction_session_timeout")
                }
            }
            fail("A sessão $pid não voltou ao pool entre as $poolSize conexões dele.")
        } finally {
            held.forEach { it.close() }
        }
    }

    private fun Connection.single(sql: String): String =
        createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `without the step transition an outer transaction idle beyond the short limit is killed while the item runs`() {
        val (_, run) = started(farDate(100))

        shouldThrow<RuntimeException> {
            tx.execute {
                jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = '$SHORT_IDLE_LIMIT'").update()
                runs.lockForUpdate(run.id).shouldNotBeNull()
                items.inOwnTransaction { Thread.sleep(ITEM_MILLIS) }
                jdbc.sql("SELECT 1").query(Int::class.java).single()
            }
        }
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a retried step whose item outlasts the short idle limit completes on the second attempt`() {
        val (transitions, run) = started(farDate(200))

        shouldThrow<IllegalStateException> {
            transitions.complete(run.id, FAKE, 1) { error("primeira tentativa que falha") }
        }
        transitions.fail(run.id, FAKE, 1, "IllegalStateException") shouldBe true
        tx.execute { runs.lockForUpdate(run.id).shouldNotBeNull().resume(now()) }
        transitions.begin(run.id) shouldBe StepStart(FAKE, 2)

        val done =
            tx.execute {
                jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = '$SHORT_IDLE_LIMIT'").update()
                transitions.complete(run.id, FAKE, 2) {
                    items.inOwnTransaction { Thread.sleep(ITEM_MILLIS) }
                    EndOfDayStepOutcome.DONE
                }
            }

        done shouldBe true
        val step = stepOf(run.id).shouldNotBeNull()
        step.status shouldBe StepStatus.COMPLETED
        step.attempts shouldBe 2
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the item transaction in REQUIRES_NEW keeps the session idle limit`() {
        val (transitions, run) = started(farDate(300))
        var outer = ""
        var item = ""
        var outerPid = 0
        var itemPid = 0

        transitions.complete(run.id, FAKE, 1) {
            outer = show("idle_in_transaction_session_timeout")
            outerPid = backendPid()
            items.inOwnTransaction {
                item = show("idle_in_transaction_session_timeout")
                itemPid = backendPid()
            }
            EndOfDayStepOutcome.DONE
        } shouldBe true

        (itemPid != outerPid) shouldBe true
        outer shouldBe STEP_IDLE_LIMIT
        item shouldBe SESSION_IDLE_LIMIT
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a concurrent transaction on another pooled connection during the step keeps the session idle limit`() {
        val (transitions, run) = started(farDate(400))
        var concurrent = ""

        transitions.complete(run.id, FAKE, 1) {
            concurrent =
                other
                    .submit<String> { tx.execute { show("idle_in_transaction_session_timeout") } }
                    .get(OTHER_WAIT_SECONDS, TimeUnit.SECONDS)
            EndOfDayStepOutcome.DONE
        } shouldBe true

        concurrent shouldBe SESSION_IDLE_LIMIT
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the step transaction keeps the session lock timeout`() {
        val (transitions, run) = started(farDate(500))
        var lockTimeout = ""

        transitions.complete(run.id, FAKE, 1) {
            lockTimeout = show("lock_timeout")
            EndOfDayStepOutcome.DONE
        } shouldBe true

        lockTimeout shouldBe SESSION_LOCK_TIMEOUT
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a refused completion of a stale attempt leaves the pooled session with the session idle limit`() {
        val (transitions, run) = started(farDate(600))
        var pid = 0

        val done =
            tx.execute {
                pid = backendPid()
                transitions.complete(run.id, FAKE, STALE_ATTEMPT) { fail("o trabalho de uma tentativa vencida rodou") }
            }

        done shouldBe false
        pooledIdleLimit(pid) shouldBe SESSION_IDLE_LIMIT
        stepOf(run.id).shouldNotBeNull().status shouldBe StepStatus.RUNNING
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a step run by the real engine sees the raised idle limit inside its execute`() {
        var inside = ""
        val step =
            FakeStep {
                inside = show("idle_in_transaction_session_timeout")
                EndOfDayStepOutcome.DONE
            }
        val run = created(farDate(700), step)
        val transitions = transitionsFor(step)
        val engine =
            EndOfDayEngine(
                runs,
                transitions,
                EndOfDayStepRegistry(listOf(step)),
                DefaultLockingTaskExecutor { _ -> Optional.of(SimpleLock {}) },
                executor,
                Duration.ofMinutes(5),
                EndOfDayRunMetrics(SimpleMeterRegistry()),
            )

        engine.execute(run.id, Duration.ofSeconds(ENGINE_WAIT_SECONDS)) shouldBe
            EndOfDayExecution.Finished(RunStatus.COMPLETED)
        inside shouldBe STEP_IDLE_LIMIT
    }

    private companion object {
        const val FAR_YEARS = 63L
        const val FAKE = "fake-idle-attack"
        const val SHORT_IDLE_LIMIT = "300ms"
        const val ITEM_MILLIS = 1500L
        const val STEP_IDLE_LIMIT = "30min"
        const val SESSION_IDLE_LIMIT = "1min"
        const val SESSION_LOCK_TIMEOUT = "10s"
        const val STALE_ATTEMPT = 99
        const val OTHER_WAIT_SECONDS = 20L
        const val ENGINE_WAIT_SECONDS = 30L
    }
}
