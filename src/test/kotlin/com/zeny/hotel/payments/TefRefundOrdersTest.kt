package com.zeny.hotel.payments

import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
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
 * O estorno do cartão TEF pela [PaymentsApi] (E25 do M7, Review Focus 4): o pedido grava a devolução e o prazo do
 * reporte, sem cadência nem pedido ao provedor; as recusas vêm na ordem do contrato e sem gravar nada; o "envio" só
 * relê; dois pedidos simultâneos da mesma venda deixam passar um só.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class TefRefundOrdersTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = TefRefundTestSupport(payments, jdbc)
    private val total = Money.of(CardPaymentsTestSupport.AMOUNT)

    @Test
    fun `the refund of a confirmed TEF sale is requested with the report deadline and nothing for a provider`() {
        val sale = support.confirmedSale()
        val before = clock.instant()

        val view = request(sale, total)

        view.status shouldBe RefundStatus.REQUESTED
        view.requestStatus shouldBe RefundRequestStatus.CLIENT_REPORT
        view.amount shouldBe total
        view.intentId shouldBe sale
        view.expiresAt.shouldNotBeNull() shouldBe view.requestedAt + Duration.ofMinutes(15)
        (view.requestedAt >= before.minusSeconds(1)) shouldBe true
        support.tefRefundCount(sale) shouldBe 1
        support.refundChecks(view.refundId) shouldBe 0
        support.providerRequests(view.refundId) shouldBe 0
    }

    @Test
    fun `the refund of a confirmed TEF capture is requested the same way`() {
        val capture = support.confirmedCapture(amount = "300.00")

        val view = request(capture, Money.of("300.00"))

        view.requestStatus shouldBe RefundRequestStatus.CLIENT_REPORT
        view.expiresAt.shouldNotBeNull()
        support.tefRefundCount(capture) shouldBe 1
        support.refundChecks(view.refundId) shouldBe 0
        support.providerRequests(view.refundId) shouldBe 0
    }

    @Test
    fun `sending a TEF refund sends nothing and rereads it, and refund reads it with the deadline`() {
        val sale = support.confirmedSale()
        val requested = request(sale, total)

        val sent = payments.sendRefund(requested.refundId)

        sent shouldBe requested
        payments.refund(requested.refundId) shouldBe requested
        support.providerRequests(requested.refundId) shouldBe 0
    }

    @Test
    fun `an unconfirmed intent is refused before anything else and nothing is written`() {
        val pending = support.pendingSale()

        refused(pending, total) shouldBe PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED
        support.refundCount(pending) shouldBe 0
    }

    @Test
    fun `a partial amount is refused with PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED and nothing is written`() {
        val sale = support.confirmedSale()

        refused(sale, Money.of("100.00")) shouldBe PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED
        refused(sale, Money.of("150.01")) shouldBe PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED
        support.refundCount(sale) shouldBe 0
        support.tefRefundCount(sale) shouldBe 0
    }

    @Test
    fun `a second refund of the same sale is refused and the first stays alone`() {
        val sale = support.confirmedSale()
        request(sale, total)

        refused(sale, total) shouldBe PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED

        support.refundCount(sale) shouldBe 1
        support.tefRefundCount(sale) shouldBe 1
    }

    @Test
    fun `an unknown refund is read as null`() {
        payments.refund(java.util.UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `two simultaneous refund requests of the same sale let one through and write nothing for the other`() {
        repeat(ROUNDS) { _ ->
            val sale = support.confirmedSale()
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val results =
                try {
                    List(2) { _ ->
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                try {
                                    payments.requestRefund(sale, total)
                                    "REQUESTED"
                                } catch (refusal: BusinessRuleException) {
                                    refusal.code.value
                                }
                            },
                        )
                    }.map { future -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }

            results.count { result -> result == "REQUESTED" } shouldBe 1
            results.single { result -> result != "REQUESTED" } shouldBeOneOf
                listOf(
                    PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED.value,
                    PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED.value,
                )
            support.refundCount(sale) shouldBe 1
            support.tefRefundCount(sale) shouldBe 1
        }
    }

    private infix fun String.shouldBeOneOf(options: List<String>) {
        (this in options) shouldBe true
    }

    private fun request(
        intent: PaymentIntentId,
        amount: Money,
    ): RefundView = payments.requestRefund(intent, amount)

    private fun refused(
        intent: PaymentIntentId,
        amount: Money,
    ) = shouldThrow<BusinessRuleException> { payments.requestRefund(intent, amount) }.code

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
