package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/**
 * O estorno TEF aprovado no terminal depois de a devolução falhar (E25 do M7): o dinheiro já saiu, então a intenção
 * não aceita novo estorno (`422 PAYMENT_REFUND_NOT_SUPPORTED`, sem gravar) e o `refundSupport` dela é `NOT_SUPPORTED`
 * (o `billing` libera o reembolso manual para registrar o que já saiu). Recusado no terminal, o novo pedido segue
 * aceito.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class TefRefundLateApprovalTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = TefRefundReportTestSupport(payments, jdbc)
    private val terminal = support.terminal

    @Test
    fun `an approved report after the expiry blocks a new refund of the intent and the support turns NOT_SUPPORTED`() {
        val refund = support.requested()
        payments.refundSupport(refund.intentId) shouldBe RefundSupport.SUPPORTED
        clock.ahead(Duration.ofMinutes(16)) {
            expirations.expireTefRefund(refund.refundId) shouldBe true
            payments.reportCardRefundResult(refund.refundId, terminal.approved()) shouldBe
                CardReportOutcome.DISCREPANCY
        }

        payments.refundSupport(refund.intentId) shouldBe RefundSupport.NOT_SUPPORTED
        shouldThrow<BusinessRuleException> { payments.requestRefund(refund.intentId, refund.amount) }
            .code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED
        support.refunds.refundCount(refund.intentId) shouldBe 1
    }

    @Test
    fun `a decline alone does not block a new refund`() {
        val refund = support.requested()
        payments.reportCardRefundResult(refund.refundId, terminal.declined()) shouldBe CardReportOutcome.DECLINED

        payments.refundSupport(refund.intentId) shouldBe RefundSupport.SUPPORTED
        payments.requestRefund(refund.intentId, refund.amount).requestStatus shouldBe RefundRequestStatus.CLIENT_REPORT
    }
}
