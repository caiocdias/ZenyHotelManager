package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/**
 * O vencimento do estorno TEF pelo job `payments-tef-expiry` (E25 do M7): a devolução `REQUESTED` de prazo passado
 * falha com `TEF_REFUND_EXPIRED` e um `PaymentRefundFailed`; a de prazo futuro e a já final não mudam; rodar de novo
 * não publica outro evento.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class TefRefundExpiryTest(
    @Autowired private val job: TefExpiryJob,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = TefRefundTestSupport(payments, jdbc)

    @Test
    fun `an overdue refund fails with TEF_REFUND_EXPIRED and one event, and a second run publishes no other`() {
        val sale = support.confirmedSale()
        val refund = payments.requestRefund(sale, support.total())
        clock.ahead(Duration.ofMinutes(16)) {
            job.run()

            support.status(refund.refundId) shouldBe "FAILED"
            support.failureCode(refund.refundId) shouldBe "TEF_REFUND_EXPIRED"
            support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 1
            job.run()
            support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 1
        }
        payments.refund(refund.refundId)?.status shouldBe RefundStatus.FAILED
    }

    @Test
    fun `the expiry is audited with the refund requested before and failed after`() {
        val sale = support.confirmedSale()
        val refund = payments.requestRefund(sale, support.total())

        clock.ahead(Duration.ofMinutes(16)) { job.run() }

        jdbc
            .sql(
                "SELECT concat(CAST(before_state ->> 'status' AS text), '>', CAST(after_state ->> 'status' AS text)) " +
                    "FROM audit.audit_entry WHERE action = 'payments.refund.expire' AND entity_id = :refund",
            ).param("refund", refund.refundId.toString())
            .query(String::class.java)
            .list() shouldBe listOf("REQUESTED>FAILED")
    }

    @Test
    fun `a refund whose deadline has not passed stays requested`() {
        val sale = support.confirmedSale()
        val refund = payments.requestRefund(sale, support.total())

        clock.ahead(Duration.ofMinutes(5)) { job.run() }

        support.status(refund.refundId) shouldBe "REQUESTED"
        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 0
    }

    @Test
    fun `a refund that is already final is not touched`() {
        val sale = support.confirmedSale()
        val refund = payments.requestRefund(sale, support.total())
        jdbc
            .sql(
                "UPDATE payments.refund SET status = 'FAILED', failed_at = now(), " +
                    "failure_code = 'TEF_REFUND_DECLINED' WHERE id = :id",
            ).param("id", refund.refundId)
            .update()

        clock.ahead(Duration.ofMinutes(16)) { job.run() }

        support.failureCode(refund.refundId) shouldBe "TEF_REFUND_DECLINED"
        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 0
    }
}
