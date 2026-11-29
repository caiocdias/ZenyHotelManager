package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardAuthorizationTestSupport.Companion.CAPTURE_PURPOSE
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeIn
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
 * Ataque do testador à pré-autorização TEF (E19 do M7): as bordas de um centavo do capturado e da sobra, o reporte de
 * captura com o valor do pré-autorizado no lugar do capturado, o mesmo reporte aprovado duas vezes ao mesmo tempo e o
 * reporte aprovado ao mesmo tempo que a expiração.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardAuthorizationAttackTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val service: PaymentIntentService,
    @Autowired private val clock: MutableClock,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `a capture one cent below the authorized releases exactly one cent`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "499.99")

        payments.reportCardResult(intent, terminal.approved(amount = "499.99")) shouldBe CardReportOutcome.RECORDED

        support.capturedAndReleased(id) shouldBe ("499.99" to "0.01")
        val view = payments.cardAuthorization(id)!!
        view.capturedAmount shouldBe Money.of("499.99")
        view.releasedAmount shouldBe Money.of("0.01")
    }

    @Test
    fun `a capture of one cent on the ceiling releases all but one cent`() {
        val id = support.authorized("1000000.00")
        shouldThrow<BusinessRuleException> { support.capture(id, "1000000.01") }.code shouldBe
            PaymentsErrorCodes.CARD_CAPTURE_EXCEEDS_AUTHORIZED
        val intent = support.capture(id, "0.01")

        payments.reportCardResult(intent, terminal.approved(amount = "0.01")) shouldBe CardReportOutcome.RECORDED

        support.capturedAndReleased(id) shouldBe ("0.01" to "999999.99")
        terminal.publications(PaymentSucceeded::class.java, intent) shouldBe 1
    }

    @Test
    fun `a capture report with the authorized amount instead of the captured one is CARD_AMOUNT_MISMATCH`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "300.00")

        listOf("500.00", "300.01", "299.99").forEach { amount ->
            shouldThrow<BusinessRuleException> {
                payments.reportCardResult(intent, terminal.approved(amount = amount))
            }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH
        }

        payments.intent(intent)?.status shouldBe PaymentIntentStatus.PENDING
        support.statusOf(id) shouldBe "AUTHORIZED"
        support.capturedAndReleased(id) shouldBe ("0.00" to "0.00")
        support.transactionKinds(intent) shouldBe emptyList()
        terminal.publications(PaymentSucceeded::class.java, intent) shouldBe 0
    }

    @Test
    fun `a capture of an already captured authorization is CARD_AUTHORIZATION_NOT_ACTIVE and the amounts stay`() {
        val id = support.authorized("500.00")
        val first = support.capture(id, "300.00")
        payments.reportCardResult(first, terminal.approved(amount = "300.00"))

        shouldThrow<ConflictException> { support.capture(id, "200.00") }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE

        support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
        support.captureIntents(id) shouldBe 1
    }

    @Test
    fun `the same approved report twice at the same time records once and answers RECORDED to both`() {
        repeat(ROUNDS) {
            val id = support.start("500.00")
            val report = terminal.approved(amount = "500.00")

            val results =
                race(
                    listOf(
                        { payments.reportCardAuthorizationResult(id, report).name },
                        { payments.reportCardAuthorizationResult(id, report).name },
                    ),
                )

            results shouldBe listOf("RECORDED", "RECORDED")
            support.reportRows(id) shouldBe 1
            support.statusOf(id) shouldBe "AUTHORIZED"
        }
    }

    @Test
    fun `an approved report racing the expiration either authorizes or is a DISCREPANCY on an EXPIRED one`() {
        val start = clock.instant()
        try {
            val ids = (1..ROUNDS).map { support.start("500.00", Duration.ofMinutes(1)) }
            clock.advance(Duration.ofMinutes(2))
            ids.forEach { id ->
                val results =
                    race(
                        listOf(
                            { payments.reportCardAuthorizationResult(id, terminal.approved(amount = "500.00")).name },
                            { service.expireCardAuthorization(id).toString() },
                        ),
                    )

                val (outcome, expired) = results
                val status = support.statusOf(id)
                (outcome to expired to status) shouldBeIn
                    listOf(
                        ("RECORDED" to "false") to "AUTHORIZED",
                        ("DISCREPANCY" to "true") to "EXPIRED",
                    )
                support.outcomes(id) shouldBe listOf(outcome)
            }
        } finally {
            clock.advance(Duration.between(clock.instant(), start))
        }
    }

    @Test
    fun `the capture start uses the purpose given and not the purpose of the authorization`() {
        val id = support.authorized("500.00")

        val view = payments.startCardCapture(id, Money.of("100.00"), CAPTURE_PURPOSE)

        payments.intent(view.intentId)?.purpose shouldBe CAPTURE_PURPOSE
        payments.cardAuthorization(id)?.purpose shouldBe PaymentPurpose("test.deposit")
    }

    /** Roda as [calls] ao mesmo tempo e devolve o resultado de cada uma, na ordem das chamadas. */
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
