package com.zeny.hotel.payments

import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Dois reportes simultâneos do mesmo terminal e NSU (Review Focus 3 da E03 do M7), com duas threads reais soltas por
 * uma barreira e sem transação externa: na mesma intenção (a trava a serializa: os dois dão `RECORDED`, um evento) e em
 * duas intenções (o índice único decide: um `RECORDED` e, no outro, `409 CARD_REPORT_CONFLICT`, nunca um `500`).
 */
@IntegrationTest
class CardReportConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardPaymentsTestSupport(payments, jdbc)

    @Test
    fun `two simultaneous reports of the same pair on the same intent record once`() {
        repeat(ROUNDS) {
            val intent = support.intent()
            val report = support.approved()

            val results =
                race(
                    listOf(
                        { payments.reportCardResult(intent, report) },
                        { payments.reportCardResult(intent, report) },
                    ),
                )

            results shouldContainExactlyInAnyOrder
                listOf(Result.Done(CardReportOutcome.RECORDED), Result.Done(CardReportOutcome.RECORDED))
            support.transactionCount(intent) shouldBe 1
            support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
            payments.intent(intent)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        }
    }

    @Test
    fun `two simultaneous reports of the same pair on two intents give one event and one conflict, never a 500`() {
        repeat(ROUNDS) {
            val first = support.intent()
            val second = support.intent()
            val nsu = support.newNsu()

            val results =
                race(
                    listOf(
                        { payments.reportCardResult(first, support.approved(nsu = nsu)) },
                        { payments.reportCardResult(second, support.approved(nsu = nsu)) },
                    ),
                )

            results shouldContainExactlyInAnyOrder
                listOf(
                    Result.Done(CardReportOutcome.RECORDED),
                    Result.Refused(PaymentsErrorCodes.CARD_REPORT_CONFLICT.value),
                )
            support.transactionCount(first) + support.transactionCount(second) shouldBe 1
            support.publications(PaymentSucceeded::class.java, first) +
                support.publications(PaymentSucceeded::class.java, second) shouldBe 1
            val statuses = listOf(first, second).map { id -> payments.intent(id)?.status }
            statuses shouldContainExactlyInAnyOrder listOf(PaymentIntentStatus.SUCCEEDED, PaymentIntentStatus.PENDING)
        }
    }

    /** Roda as [calls] ao mesmo tempo: o resultado de cada uma, ou o código do conflito (outra exceção falha). */
    private fun race(calls: List<() -> CardReportOutcome>): List<Result> {
        val barrier = CyclicBarrier(calls.size)
        val pool = Executors.newFixedThreadPool(calls.size)
        return try {
            calls
                .map { call ->
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            try {
                                Result.Done(call())
                            } catch (conflict: ConflictException) {
                                Result.Refused(conflict.code.value)
                            }
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private sealed interface Result {
        data class Done(
            val outcome: CardReportOutcome,
        ) : Result

        data class Refused(
            val code: String,
        ) : Result
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
