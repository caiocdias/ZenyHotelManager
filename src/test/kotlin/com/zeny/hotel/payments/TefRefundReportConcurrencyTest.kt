package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.TERMINAL
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O reporte do estorno TEF sob concorrência, com duas transações reais (E25 do M7, Review Focus 1): o reporte aprovado
 * e o vencimento pelo job ao mesmo tempo têm exatamente um desfecho (a devolução confirmada com um `PaymentRefunded`,
 * ou vencida com o reporte `DISCREPANCY` e a divergência, sem `PaymentRefunded`); dois reportes do mesmo par para duas
 * devoluções gravam um só, e o outro é `409 CARD_REPORT_CONFLICT`.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class TefRefundReportConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = TefRefundReportTestSupport(payments, jdbc)
    private val terminal = support.terminal

    @Test
    fun `an approved report racing the expiry job ends in exactly one outcome`() {
        repeat(ROUNDS) {
            val refund = support.requested()
            val report = terminal.approved()
            lateinit var results: List<String>

            clock.ahead(Duration.ofMinutes(16)) {
                results =
                    race(
                        listOf(
                            { payments.reportCardRefundResult(refund.refundId, report).name },
                            { if (expirations.expireTefRefund(refund.refundId)) "EXPIRED" else "NOT_EXPIRED" },
                        ),
                    )
            }

            results.toSet() shouldBeIn listOf(setOf("RECORDED", "NOT_EXPIRED"), setOf("DISCREPANCY", "EXPIRED"))
            val refunded = support.events(PaymentRefunded::class.java, refund.refundId)
            val failed = support.events(PaymentRefundFailed::class.java, refund.refundId)
            if ("RECORDED" in results) {
                support.refunds.status(refund.refundId) shouldBe "SUCCEEDED"
                (refunded to failed) shouldBe (1 to 0)
                support.outcomes(refund.refundId) shouldBe listOf("RECORDED")
                support.discrepancies(refund.refundId) shouldBe 0
            } else {
                support.refunds.status(refund.refundId) shouldBe "FAILED"
                (refunded to failed) shouldBe (0 to 1)
                support.outcomes(refund.refundId) shouldBe listOf("DISCREPANCY")
                support.discrepancies(refund.refundId) shouldBe 1
            }
        }
    }

    @Test
    fun `two reports of the same pair for two refunds record one and the other is CARD_REPORT_CONFLICT`() {
        repeat(ROUNDS) {
            val first = support.requested()
            val second = support.requested()
            val nsu = terminal.newNsu()

            val results =
                race(
                    listOf(
                        { payments.reportCardRefundResult(first.refundId, terminal.approved(nsu = nsu)).name },
                        { payments.reportCardRefundResult(second.refundId, terminal.approved(nsu = nsu)).name },
                    ),
                )

            results shouldContainExactlyInAnyOrder listOf("RECORDED", PaymentsErrorCodes.CARD_REPORT_CONFLICT.value)
            support.rowsWithPair(TERMINAL, nsu) shouldBe 1
            val ids = listOf(first.refundId, second.refundId)
            ids.map { id -> support.refunds.status(id) } shouldContainExactlyInAnyOrder listOf("SUCCEEDED", "REQUESTED")
            ids.sumOf { id -> support.events(PaymentRefunded::class.java, id) } shouldBe 1
        }
    }

    /** Roda as [calls] ao mesmo tempo: o resultado de cada uma, ou o código do conflito (outra exceção falha). */
    private fun race(calls: List<() -> String>): List<String> {
        val barrier = CyclicBarrier(calls.size)
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            calls
                .map { call ->
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            try {
                                call()
                            } catch (conflict: ConflictException) {
                                conflict.code.value
                            }
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
