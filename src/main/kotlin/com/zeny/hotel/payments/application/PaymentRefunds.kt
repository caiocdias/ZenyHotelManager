package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Money
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** As devoluções na transação corrente. */
interface PaymentRefundStore {
    fun add(refund: PaymentRefund)

    /** A devolução sem trava; `null` se não existe. */
    fun refund(id: UUID): PaymentRefund?

    /** A devolução com a linha travada (`SELECT … FOR UPDATE`), relida do banco; `null` se não existe. */
    fun refundForUpdate(id: UUID): PaymentRefund?

    /** A soma das devoluções pedidas ou confirmadas da intenção: o que já saiu, ou vai sair, do valor confirmado. */
    fun committedAmount(intentId: PaymentIntentId): Money

    fun flush()
}

/**
 * As devoluções de uma intenção confirmada (D3 da E01 do M7): o pedido, com a referência idempotente gerada pelo
 * servidor, e o resultado do provedor. O envio do pedido ao provedor é da E14 e da E02; a API pública, da E02/E04.
 * Duas devoluções simultâneas da mesma intenção se enfileiram pela trava da intenção e nunca passam do confirmado (o
 * banco confere de novo). Pedido, confirmação e recusa travam sempre a intenção antes da devolução (a mesma ordem, sem
 * impasse): duas confirmações simultâneas da mesma intenção se enfileiram, e a segunda já soma a primeira no total.
 */
@Service
class PaymentRefunds(
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val events: ApplicationEventPublisher,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede a devolução de [amount] (positivo) da intenção [intentId]: só até o disponível, que é o valor confirmado
     * menos as devoluções pedidas ou confirmadas (nada, se a intenção não está `SUCCEEDED`); acima,
     * `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`. Intenção inexistente: `IllegalArgumentException` (erro de programação).
     */
    @Audited(PaymentsAudit.REQUEST_REFUND)
    @Transactional
    fun request(
        intentId: PaymentIntentId,
        amount: Money,
    ): PaymentRefund {
        val intent = requireNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        val available =
            if (intent.status == PaymentIntentStatus.SUCCEEDED) {
                intent.amount - refunds.committedAmount(intent.id)
            } else {
                Money.ZERO
            }
        val refund = PaymentRefund.request(intent.id, amount, available, now())
        audit.created(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        refunds.add(refund)
        refunds.flush()
        return refund
    }

    /**
     * O provedor confirmou a devolução [refundId]: passa a `SUCCEEDED` e publica [PaymentRefunded] com o total
     * devolvido da intenção. Repetida, nada muda. Já recusada: `IllegalStateException`.
     */
    @Audited(PaymentsAudit.CONFIRM_REFUND)
    @Transactional
    fun confirm(
        refundId: UUID,
        now: Instant,
    ): PaymentRefund {
        val (intent, refund) = locked(refundId)
        if (refund.confirm(micros(now))) {
            refunds.flush()
            events.publishEvent(
                PaymentRefunded(
                    intent.id.value,
                    refund.id,
                    intent.purpose.value,
                    intent.target.type,
                    intent.target.id,
                    refund.amount,
                    intents.refundedAmount(intent.id),
                ),
            )
        }
        return refund
    }

    /**
     * O provedor recusou a devolução [refundId], com o [code] estável: passa a `FAILED`, e o valor volta ao disponível.
     * Repetida, nada muda. Já confirmada: `IllegalStateException`.
     */
    @Audited(PaymentsAudit.FAIL_REFUND)
    @Transactional
    fun fail(
        refundId: UUID,
        code: String,
        now: Instant,
    ): PaymentRefund {
        val (_, refund) = locked(refundId)
        if (refund.fail(code, micros(now))) refunds.flush()
        return refund
    }

    /**
     * A intenção e a devolução [id], travadas nessa ordem (a do [request]). A intenção da devolução nunca muda, então
     * lê-la antes da trava é seguro; a devolução é relida depois, já travada.
     */
    private fun locked(id: UUID): Pair<PaymentIntent, PaymentRefund> {
        val intentId = requireNotNull(refunds.refund(id)) { "Devolução $id inexistente" }.intentId
        val intent = checkNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        val refund = checkNotNull(refunds.refundForUpdate(id)) { "Devolução $id inexistente" }
        audit.track(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        return intent to refund
    }

    private fun now(): Instant = micros(clock.instant())

    private fun micros(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)
}
