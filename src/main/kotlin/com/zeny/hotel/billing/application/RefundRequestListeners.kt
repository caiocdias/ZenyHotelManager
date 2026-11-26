package com.zeny.hotel.billing.application

import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.stereotype.Component

/** Escuta o resultado da devolução do `payments` (D5 da E17 do M7). */
@Component
class RefundRequestListeners(
    private val refunds: RefundRequestService,
) {
    @ApplicationModuleListener
    fun on(event: PaymentRefunded) {
        if (event.targetType != BillingPaymentIntents.FOLIO_TARGET) return
        refunds.confirm(event)
    }

    @ApplicationModuleListener
    fun on(event: PaymentRefundFailed) {
        if (event.targetType != BillingPaymentIntents.FOLIO_TARGET) return
        refunds.fail(event)
    }
}
