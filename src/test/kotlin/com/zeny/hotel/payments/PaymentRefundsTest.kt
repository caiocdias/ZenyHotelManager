package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A devolução como linha (D3 da E01 do M7): pedida só de uma intenção confirmada e até o disponível (o confirmado menos
 * as devoluções pedidas ou confirmadas), confirmada ou recusada pelo provedor, com o estado "devolvida" derivado da
 * soma das confirmadas ([PaymentIntentSummary.refundedAmount]) e [PaymentRefunded] em cada confirmação. A intenção
 * continua `SUCCEEDED`.
 */
@IntegrationTest
@RecordApplicationEvents
class PaymentRefundsTest(
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val payments: PaymentsApi,
    @Autowired store: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
) {
    // Só por campo (ou parâmetro do método de teste), não pelo construtor.
    @Suppress("VarCouldBeVal") // lateinit, injetado pelo Spring
    @Autowired
    private lateinit var events: ApplicationEvents

    private val fixtures = PaymentIntentFixtures(store, transactions, jdbc)

    @Test
    fun `a partial and then a total refund add up and each publishes PaymentRefunded`() {
        val intent = fixtures.succeeded("100.00")

        val partial = refunds.request(intent.id, Money.of("30.00"))
        partial.status shouldBe PaymentRefundStatus.REQUESTED
        partial.intentId shouldBe intent.id
        partial.amount shouldBe Money.of("30.00")
        partial.reference shouldMatch Regex("^[a-z]{32}$")
        refundedOf(intent.id) shouldBe Money.ZERO

        val partialAt = fixtures.now()
        refunds.confirm(partial.id, partialAt).status shouldBe PaymentRefundStatus.SUCCEEDED
        refundedOf(intent.id) shouldBe Money.of("30.00")

        val rest = refunds.request(intent.id, Money.of("70.00"))
        val restAt = fixtures.now()
        refunds.confirm(rest.id, restAt)
        refunds.confirm(rest.id, fixtures.now()).status shouldBe PaymentRefundStatus.SUCCEEDED

        val summary = checkNotNull(payments.intent(intent.id))
        summary.refundedAmount shouldBe summary.amount
        summary.status shouldBe PaymentIntentStatus.SUCCEEDED
        events.stream(PaymentRefunded::class.java).toList() shouldContainExactly
            listOf(
                refunded(intent, partial.id, "30.00", "30.00", partialAt),
                refunded(intent, rest.id, "70.00", "100.00", restAt),
            )
        shouldThrow<BusinessRuleException> { refunds.request(intent.id, Money.of("0.01")) }
            .code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED

        val requestTrail = fixtures.trail("payments.refund.request", partial.id).single()
        requestTrail.entityType shouldBe "payments.refund"
        requestTrail.userId shouldBe null
        requestTrail.before shouldBe null
        checkNotNull(requestTrail.after) shouldContain "\"REQUESTED\""
        requestTrail.after shouldNotContain partial.reference
        val confirmTrail = fixtures.trail("payments.refund.confirm", rest.id).single()
        checkNotNull(confirmTrail.before) shouldContain "\"REQUESTED\""
        checkNotNull(confirmTrail.after) shouldContain "\"SUCCEEDED\""
        fixtures.trail("payments.refund.confirm", partial.id) shouldHaveSize 1
    }

    @Test
    fun `a refund never passes the available amount, and a failed one frees it`() {
        val intent = fixtures.succeeded("50.00")
        val requested = refunds.request(intent.id, Money.of("40.00"))

        shouldThrow<BusinessRuleException> { refunds.request(intent.id, Money.of("10.01")) }
            .code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED

        val failed = refunds.fail(requested.id, "PROVIDER_REJECTED", fixtures.now())
        failed.status shouldBe PaymentRefundStatus.FAILED
        failed.failureCode shouldBe "PROVIDER_REJECTED"
        refunds.fail(requested.id, "PROVIDER_REJECTED", fixtures.now()).status shouldBe PaymentRefundStatus.FAILED
        val failTrail = fixtures.trail("payments.refund.fail", requested.id).single()
        failTrail.entityType shouldBe "payments.refund"
        checkNotNull(failTrail.after) shouldContain "PROVIDER_REJECTED"
        shouldThrow<IllegalStateException> { refunds.confirm(requested.id, fixtures.now()) }
        shouldThrow<IllegalArgumentException> { refunds.fail(requested.id, "Recusado pelo banco", fixtures.now()) }

        refunds.request(intent.id, Money.of("50.00")).status shouldBe PaymentRefundStatus.REQUESTED
        refundedOf(intent.id) shouldBe Money.ZERO
        events.stream(PaymentRefunded::class.java).count() shouldBe 0
    }

    @Test
    fun `only a confirmed intent is refunded`() {
        listOf(fixtures.pending("10.00"), fixtures.failed("10.00"), fixtures.expired("10.00")).forEach { intent ->
            shouldThrow<BusinessRuleException> { refunds.request(intent.id, Money.of("1.00")) }
                .code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED
        }
    }

    @Test
    fun `two simultaneous refunds never pass the confirmed amount`() {
        val intent = fixtures.succeeded("100.00")
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            runCatching { refunds.request(intent.id, Money.of("60.00")) }
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        outcomes.filter { it.isSuccess } shouldHaveSize 1
        val refused = outcomes.single { it.isFailure }.exceptionOrNull()
        (refused as BusinessRuleException).code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED
        jdbc
            .sql("SELECT sum(amount) FROM payments.refund WHERE intent_id = :intent")
            .param("intent", intent.id.value)
            .query(BigDecimal::class.java)
            .single() shouldBe BigDecimal("60.00")
    }

    @Test
    fun `two simultaneous confirmations of refunds of one intent end with a PaymentRefunded for the whole amount`() {
        repeat(CONCURRENT_ROUNDS) { _ ->
            val intent = fixtures.succeeded("100.00")
            val partial = refunds.request(intent.id, Money.of("30.00"))
            val rest = refunds.request(intent.id, Money.of("70.00"))
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                listOf(partial.id, rest.id)
                    .map { refundId ->
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                refunds.confirm(refundId, fixtures.now())
                            },
                        )
                    }.forEach { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

            val published =
                events
                    .stream(PaymentRefunded::class.java)
                    .filter { it.intentId == intent.id.value }
                    .toList()
            published.map { it.refundId } shouldContainExactlyInAnyOrder listOf(partial.id, rest.id)
            published.map { it.refundedTotal } shouldContain Money.of("100.00")
            refundedOf(intent.id) shouldBe Money.of("100.00")
        }
    }

    private fun refundedOf(id: PaymentIntentId): Money = checkNotNull(payments.intent(id)).refundedAmount

    private fun refunded(
        intent: PaymentIntent,
        refundId: UUID,
        amount: String,
        total: String,
        refundedAt: Instant,
    ) = PaymentRefunded(
        intent.id.value,
        refundId,
        intent.purpose.value,
        intent.target.type,
        intent.target.id,
        Money.of(amount),
        Money.of(total),
        refundedAt,
    )

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val CONCURRENT_ROUNDS = 5
    }
}
