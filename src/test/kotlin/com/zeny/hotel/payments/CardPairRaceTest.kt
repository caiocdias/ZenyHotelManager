package com.zeny.hotel.payments

import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Um terminal e um NSU são uma operação só também na corrida entre tabelas (E33 do M7): o reporte de um tipo ainda não
 * confirmado segura a trava consultiva do par, e o reporte do mesmo par em outro tipo (outra tabela, sem índice comum)
 * espera por ela (`pg_blocking_pids`) e, depois do commit, vê o par gravado: `409 CARD_REPORT_CONFLICT`, sem gravar
 * nada. Sem a trava, a leitura do segundo não via o primeiro e os dois gravavam.
 */
@IntegrationTest
class CardPairRaceTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired transactionManager: PlatformTransactionManager,
) {
    private val authorizations = CardAuthorizationTestSupport(payments, jdbc)
    private val refunds = TefRefundReportTestSupport(payments, jdbc)
    private val terminal = authorizations.reports
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a pre-authorization of the pair of a sale not yet committed waits and conflicts`() {
        val nsu = terminal.newNsu()
        val sale = terminal.intent(AMOUNT)
        val pending = authorizations.start(AMOUNT)

        race(
            first = { payments.reportCardResult(sale, approved(nsu)) },
            second = { payments.reportCardAuthorizationResult(pending, approved(nsu)) },
        )

        terminal.transactionCount(sale) shouldBe 1
        authorizations.statusOf(pending) shouldBe "PENDING"
        authorizations.reportRows(pending) shouldBe 0
    }

    @Test
    fun `a TEF refund of the pair of a pre-authorization not yet committed waits and conflicts`() {
        val nsu = terminal.newNsu()
        val pending = authorizations.start(AMOUNT)
        val refund = refunds.requested(AMOUNT)

        race(
            first = { payments.reportCardAuthorizationResult(pending, approved(nsu)) },
            second = { payments.reportCardRefundResult(refund.refundId, approved(nsu)) },
        )

        authorizations.statusOf(pending) shouldBe "AUTHORIZED"
        refunds.outcomes(refund.refundId) shouldBe emptyList()
    }

    @Test
    fun `a sale and a release of the pair of a TEF refund not yet committed wait and conflict`() {
        val nsu = terminal.newNsu()
        val refund = refunds.requested(AMOUNT)
        val sale = terminal.intent(AMOUNT)
        val authorized = authorizations.authorized(AMOUNT)

        race(
            first = { payments.reportCardRefundResult(refund.refundId, approved(nsu)) },
            second = { payments.reportCardResult(sale, approved(nsu)) },
        )
        shouldThrow<ConflictException> {
            payments.reportCardAuthorizationRelease(authorized, approved(nsu))
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT

        refunds.outcomes(refund.refundId) shouldBe listOf("RECORDED")
        terminal.transactionCount(sale) shouldBe 0
        payments.intent(sale)?.status shouldBe PaymentIntentStatus.PENDING
        authorizations.releaseOutcomes(authorized) shouldBe emptyList()
    }

    private fun approved(nsu: String) = terminal.approved(nsu = nsu, amount = AMOUNT)

    /**
     * O [first] roda numa transação que fica aberta até o [second], em outra thread, esperar uma trava da sessão dela;
     * só então confirma. O [first] grava; o [second] é `409 CARD_REPORT_CONFLICT`.
     */
    private fun race(
        first: () -> CardReportOutcome,
        second: () -> CardReportOutcome,
    ) {
        val pool = Executors.newFixedThreadPool(2)
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        var holder = 0
        try {
            val committed =
                pool.submit<CardReportOutcome> {
                    transactions.execute {
                        val outcome = first()
                        holder = jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single()
                        opened.countDown()
                        release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        outcome
                    }
                }
            check(opened.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "O primeiro reporte não abriu a transação" }
            val waiting = pool.submit<CardReportOutcome> { second() }
            awaitBlockedBy(holder, waiting)
            release.countDown()

            committed.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe CardReportOutcome.RECORDED
            val failure = shouldThrow<ExecutionException> { waiting.get(WAIT_SECONDS, TimeUnit.SECONDS) }.cause
            withClue("o segundo reporte do par") {
                (failure as? ConflictException)?.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
            }
        } finally {
            release.countDown()
            pool.shutdown()
            pool.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    /** Espera alguma sessão esperar uma trava da sessão [holder], com [waiting] ainda no ar. */
    private fun awaitBlockedBy(
        holder: Int,
        waiting: Future<*>,
    ) {
        await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until {
            withClue("o segundo reporte terminou sem esperar a trava do primeiro") { waiting.isDone shouldBe false }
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
        const val WAIT_SECONDS = 30L
        const val AMOUNT = "150.00"
    }
}
