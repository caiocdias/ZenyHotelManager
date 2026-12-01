package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundObservation
import com.zeny.hotel.payments.application.RefundOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A verificação do estorno Smart POS pela consulta da order (E24 do M7): o reembolso processado confirma a devolução
 * com um só `PaymentRefunded`; o recusado a recusa com um só `PaymentRefundFailed`; o em andamento segue a cadência; o
 * reembolso que não é o da devolução não aplica nada; a observação contrária ao estado final vira a divergência da
 * devolução, sem `endToEndId`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalRefundChecksTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired checks: TerminalOperationChecks,
    @Autowired private val refundChecks: RefundChecks,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val events: RefundEvents,
) : FakePspIntegrationTest() {
    private val support = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val total = Money.of(TerminalOperationTestSupport.AMOUNT)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    /** Uma venda confirmada com o estorno enviado (o adquirente devolveu o reembolso em andamento). */
    private fun sentRefund(): Pair<TerminalRefundTestSupport.Sale, UUID> {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        support.stubRefund(sale, 201, support.order(sale, "processed", refund()))
        payments.sendRefund(requested.refundId).requestStatus shouldBe RefundRequestStatus.SENT
        return sale to requested.refundId
    }

    @Test
    fun `the refunded order confirms the refund once`() {
        val (sale, refundId) = sentRefund()
        support.stubOrder(sale, support.refundedOrder(sale))

        refundChecks.check(refundId) shouldBe RefundCheckOutcome.Confirmed
        refundChecks.check(refundId) shouldBe RefundCheckOutcome.NotApplicable

        payments.refund(refundId)?.status shouldBe RefundStatus.SUCCEEDED
        events.refundedCount(refundId) shouldBe 1
        events.failedCount(refundId) shouldBe 0
        payments.intent(sale.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `a refund in process follows the cadence`() {
        val (sale, refundId) = sentRefund()
        support.stubOrder(sale, support.order(sale, "processed", refund(status = "in_process")))

        refundChecks.check(refundId) shouldBe RefundCheckOutcome.StillProcessing

        payments.refund(refundId)?.status shouldBe RefundStatus.REQUESTED
        events.refundedCount(refundId) shouldBe 0
    }

    @Test
    fun `a refund rejected by the acquirer fails the refund once`() {
        val (sale, refundId) = sentRefund()
        support.stubOrder(sale, support.order(sale, "processed", refund(status = "rejected")))

        refundChecks.check(refundId) shouldBe RefundCheckOutcome.Failed
        refundChecks.check(refundId) shouldBe RefundCheckOutcome.NotApplicable

        payments.refund(refundId)?.status shouldBe RefundStatus.FAILED
        events.failedCount(refundId) shouldBe 1
    }

    @Test
    fun `a refund of another id or amount, or an order without the refund, applies nothing`() {
        val (sale, refundId) = sentRefund()
        listOf(
            support.order(sale, "processed", refund(id = "REFOTHER", status = "rejected")),
            support.order(sale, "processed"),
        ).forEach { body ->
            support.stubOrder(sale, body)
            refundChecks.check(refundId) shouldBe
                RefundCheckOutcome.QueryFailed(com.zeny.hotel.payments.application.ProviderFailure.UNKNOWN_OUTCOME)
        }
        payments.refund(refundId)?.status shouldBe RefundStatus.REQUESTED
        events.failedCount(refundId) shouldBe 0
    }

    @Test
    fun `an observation against the final state records the refund discrepancy without endToEndId`() {
        val (sale, refundId) = sentRefund()
        support.stubOrder(sale, support.order(sale, "processed", refund(status = "rejected")))
        refundChecks.check(refundId) shouldBe RefundCheckOutcome.Failed

        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        refunds.apply(refundId, RefundObservation.Refunded, now) shouldBe
            RefundOutcome.Discrepancy(ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)
        refunds.apply(refundId, RefundObservation.Refunded, now) shouldBe
            RefundOutcome.Discrepancy(ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)

        jdbc
            .sql(
                "SELECT kind, observed_end_to_end_id, observed_amount FROM payments.confirmation_discrepancy " +
                    "WHERE refund_id = :id",
            ).param("id", refundId)
            .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getBigDecimal(3)) }
            .list() shouldBe listOf(Triple("REFUNDED_AFTER_FAILURE", null, total.amount))
        payments.refund(refundId)?.status shouldBe RefundStatus.FAILED
    }
}
