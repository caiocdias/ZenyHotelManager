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
 * A captura da pré-autorização TEF sob concorrência (E19 do M7): duas capturas ao mesmo tempo dão uma intenção só, e o
 * reporte da captura com a liberação ao mesmo tempo nunca deixa a pré-autorização capturada e liberada, sem *deadlock*
 * (a ordem das travas é intenção → pré-autorização).
 */
@IntegrationTest
class CardCaptureConcurrencyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `two simultaneous captures of the same authorization create one intent and one CARD_CAPTURE_IN_PROGRESS`() {
        repeat(ROUNDS) {
            val id = support.authorized("500.00")

            val results =
                race(
                    listOf(
                        { support.capture(id, "300.00").let { "STARTED" } },
                        { support.capture(id, "200.00").let { "STARTED" } },
                    ),
                )

            results shouldContainExactlyInAnyOrder
                listOf("STARTED", PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS.value)
            support.captureIntents(id) shouldBe 1
        }
    }

    @Test
    fun `a capture report and a release at the same time never leave the authorization captured and released`() {
        repeat(ROUNDS) {
            val id = support.authorized("500.00")
            val capture = support.capture(id, "300.00")

            val results =
                race(
                    listOf(
                        { payments.reportCardResult(capture, terminal.approved(amount = "300.00")).name },
                        { payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00")).name },
                    ),
                )

            // A captura estava pendente quando a liberação travou a pré-autorização, ou já a tinha capturado:
            // a liberação é sempre a divergência, e a captura sempre passa.
            results shouldContainExactlyInAnyOrder listOf("RECORDED", "DISCREPANCY")
            support.statusOf(id) shouldBe "CAPTURED"
            support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
            support.releaseOutcomes(id) shouldBe listOf("DISCREPANCY")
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
