package com.zeny.hotel.endofday

import com.zaxxer.hikari.HikariDataSource
import com.zeny.hotel.endofday.application.EndOfDayIssues
import com.zeny.hotel.endofday.application.EndOfDayItems
import com.zeny.hotel.endofday.application.EndOfDayRunTransitions
import com.zeny.hotel.endofday.application.EndOfDayStepContext
import com.zeny.hotel.endofday.application.EndOfDayStepHandler
import com.zeny.hotel.endofday.application.EndOfDayStepOutcome
import com.zeny.hotel.endofday.application.EndOfDayStepRegistry
import com.zeny.hotel.endofday.domain.EndOfDayRun
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.endofday.domain.RunTrigger
import com.zeny.hotel.endofday.domain.StepSlot
import com.zeny.hotel.endofday.domain.StepStart
import com.zeny.hotel.endofday.domain.StepStatus
import com.zeny.hotel.endofday.infrastructure.EndOfDayIssueRepository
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
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.AutowireCapableBeanFactory
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * A transação de uma etapa do fechamento e o `idle_in_transaction_session_timeout` (M8 E20): enquanto o trabalho por
 * item roda em `REQUIRES_NEW`, a transação da etapa fica ociosa; o limite da sessão (60 s) a derrubaria. A transição
 * [EndOfDayRunTransitions.complete] sobe o limite só na transação dela (`SET LOCAL`), sem vazar para a conexão do pool.
 *
 * No banco isolado, como o [EndOfDayRunTransitionsTest]: as execuções ficam 62 anos à frente da data operacional, sem
 * tocar na data corrente. O limite em vigor na transação de fora é encurtado com `SET LOCAL` (não espera os 60 s).
 */
@EndOfDayIntegrationTest
@Import(EndOfDayProductionStepsExcluded::class)
@Suppress("LongParameterList") // os repositórios e os apoios de transação, JDBC, auditoria e relógio
class EndOfDayIdleTransactionTest(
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
    private class FakeStep : EndOfDayStepHandler {
        override val name: String = "fake-idle"
        override val position: Int = 10

        override fun execute(context: EndOfDayStepContext) = EndOfDayStepOutcome.DONE
    }

    private val step = FakeStep()

    private fun farDate(days: Long): LocalDate = hotelApi.currentBusinessDate().plusYears(FAR_YEARS).plusDays(days)

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun started(date: LocalDate): Pair<EndOfDayRunTransitions, EndOfDayRun> {
        val run =
            tx.execute {
                runs.save(
                    EndOfDayRun.start(
                        date,
                        RunTrigger.AUTOMATIC,
                        null,
                        listOf(StepSlot(step.name, step.position)),
                        now(),
                    ),
                )
            }
        val transitions =
            beanFactory.initializeBean(
                EndOfDayRunTransitions(
                    runs,
                    EndOfDayIssues(issues, notifications, clock),
                    EndOfDayStepRegistry(listOf(step)),
                    audit,
                    clock,
                    realtime,
                ),
                "endOfDayRunTransitionsUnderTest",
            ) as EndOfDayRunTransitions
        transitions.begin(run.id) shouldBe StepStart(step.name, 1)
        return transitions to run
    }

    private fun stepStatus(id: EndOfDayRunId): StepStatus? =
        tx.execute {
            runs
                .lockForUpdate(id)
                .shouldNotBeNull()
                .steps
                .single()
                .status
        }

    private fun backendPid(): Int = jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single()

    private fun idleLimit(): String =
        jdbc.sql("SHOW idle_in_transaction_session_timeout").query(String::class.java).single()

    /**
     * O limite da sessão [pid] já devolvida ao pool: segura ao mesmo tempo até `maximum-pool-size` conexões do pool
     * (então chega a todas), até achar a da sessão [pid], e lê o limite nela.
     */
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
    fun `a step whose own-transaction item outlasts the idle limit of the outer transaction completes`() {
        val (transitions, run) = started(farDate(100))

        val done =
            tx.execute {
                jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = '$SHORT_IDLE_LIMIT'").update()
                transitions.complete(run.id, step.name, 1) {
                    items.inOwnTransaction { Thread.sleep(ITEM_MILLIS) }
                    EndOfDayStepOutcome.DONE
                }
            }

        done shouldBe true
        stepStatus(run.id) shouldBe StepStatus.COMPLETED
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the step transaction raises the idle limit only for itself`() {
        val (transitions, run) = started(farDate(200))
        var pid = 0
        var inside = ""

        val done =
            transitions.complete(run.id, step.name, 1) {
                pid = backendPid()
                inside = idleLimit()
                EndOfDayStepOutcome.DONE
            }

        done shouldBe true
        inside shouldBe STEP_IDLE_LIMIT
        pooledIdleLimit(pid) shouldBe SESSION_IDLE_LIMIT
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a failing step leaves the pooled session with the session idle limit`() {
        val (transitions, run) = started(farDate(300))
        var pid = 0

        shouldThrow<IllegalStateException> {
            transitions.complete(run.id, step.name, 1) {
                pid = backendPid()
                error("etapa de teste que falha")
            }
        }

        pid shouldNotBe 0
        pooledIdleLimit(pid) shouldBe SESSION_IDLE_LIMIT
        stepStatus(run.id) shouldBe StepStatus.RUNNING
    }

    private companion object {
        const val FAR_YEARS = 62L
        const val SHORT_IDLE_LIMIT = "300ms"
        const val ITEM_MILLIS = 1500L
        const val STEP_IDLE_LIMIT = "30min"
        const val SESSION_IDLE_LIMIT = "1min"
    }
}
