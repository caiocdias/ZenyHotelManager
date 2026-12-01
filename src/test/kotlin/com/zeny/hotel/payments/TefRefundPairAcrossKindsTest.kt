package com.zeny.hotel.payments

import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * Um terminal e um NSU são uma operação só (E19 do M7), também com o estorno TEF (E25 do M7, Review Focus 2): o par já
 * gravado como venda, captura, pré-autorização ou liberação reportado como estorno é `409 CARD_REPORT_CONFLICT`, e o
 * par de um estorno reportado como venda, captura, pré-autorização ou liberação também, sem gravar nada.
 */
@IntegrationTest
class TefRefundPairAcrossKindsTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
) {
    private val support = TefRefundReportTestSupport(payments, jdbc)
    private val authorizations = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.terminal

    @Test
    fun `a sale pair reported as a refund is a conflict and the refund stays requested`() {
        val nsu = terminal.newNsu()
        val sale = terminal.intent()
        payments.reportCardResult(sale, terminal.approved(nsu = nsu)) shouldBe CardReportOutcome.RECORDED
        val refund = payments.requestRefund(sale, support.refunds.total())

        conflictOnRefund(refund, nsu)
    }

    @Test
    fun `a capture pair reported as a refund is a conflict`() {
        val nsu = terminal.newNsu()
        val capture = authorizations.capture(authorizations.authorized("150.00"), "150.00")
        payments.reportCardResult(capture, terminal.approved(nsu = nsu)) shouldBe CardReportOutcome.RECORDED

        conflictOnRefund(support.requested(), nsu)
    }

    @Test
    fun `a pre-authorization pair or a release pair reported as a refund is a conflict`() {
        val id = authorizations.start("150.00")
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(id, terminal.approved(nsu = nsu)) shouldBe CardReportOutcome.RECORDED
        val releaseNsu = terminal.newNsu()
        payments.reportCardAuthorizationRelease(id, terminal.approved(nsu = releaseNsu)) shouldBe
            CardReportOutcome.RECORDED

        conflictOnRefund(support.requested(), nsu)
        conflictOnRefund(support.requested(), releaseNsu)
    }

    @Test
    fun `a refund pair reported as a sale, a capture, a pre-authorization or a release is a conflict`() {
        val refund = support.requested()
        val nsu = terminal.newNsu()
        payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu)) shouldBe
            CardReportOutcome.RECORDED
        val sale = terminal.intent()
        val authorized = authorizations.authorized("150.00")
        val capture = authorizations.capture(authorized, "150.00")
        val pending = authorizations.start("150.00")

        conflict { payments.reportCardResult(sale, terminal.approved(nsu = nsu)) }
        conflict { payments.reportCardResult(sale, terminal.declined(nsu = nsu)) }
        conflict { payments.reportCardResult(capture, terminal.approved(nsu = nsu)) }
        conflict { payments.reportCardAuthorizationResult(pending, terminal.approved(nsu = nsu)) }
        conflict { payments.reportCardAuthorizationRelease(authorized, terminal.approved(nsu = nsu)) }

        payments.intent(sale)?.status shouldBe PaymentIntentStatus.PENDING
        payments.intent(capture)?.status shouldBe PaymentIntentStatus.PENDING
        terminal.transactionCount(sale) + terminal.transactionCount(capture) shouldBe 0
        authorizations.statusOf(pending) shouldBe "PENDING"
        authorizations.reportRows(pending) shouldBe 0
        authorizations.statusOf(authorized) shouldBe "AUTHORIZED"
        authorizations.releaseOutcomes(authorized) shouldBe emptyList()
    }

    /** O reporte aprovado e o recusado do estorno com o par [nsu] são `409`, e nada muda no estorno. */
    private fun conflictOnRefund(
        refund: RefundView,
        nsu: String,
    ) {
        conflict { payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu)) }
        conflict { payments.reportCardRefundResult(refund.refundId, terminal.declined(nsu = nsu)) }
        support.outcomes(refund.refundId) shouldBe emptyList()
        support.refunds.status(refund.refundId) shouldBe "REQUESTED"
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 0
        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 0
    }

    private fun conflict(call: () -> Unit) {
        shouldThrow<ConflictException> { call() }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
    }
}
