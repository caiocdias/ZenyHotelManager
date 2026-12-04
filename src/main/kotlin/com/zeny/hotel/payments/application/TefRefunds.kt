package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.RefundRequestStatus
import com.zeny.hotel.payments.RefundStatus
import com.zeny.hotel.payments.RefundView
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ErrorCode
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O prazo do reporte do estorno TEF (`payments.tef_refund`, *append-only*), na transação corrente. */
interface TefRefundStore {
    /** Marca a devolução [refundId] como estorno TEF, com o prazo do reporte [expiresAt]; uma por devolução. */
    fun add(
        refundId: UUID,
        expiresAt: Instant,
        now: Instant,
    )

    /** O prazo do reporte da devolução [refundId]; `null` se ela não é um estorno TEF. */
    fun expiresAt(refundId: UUID): Instant? = expiresAtAll(listOf(refundId))[refundId]

    /** Os prazos das devoluções de [refundIds] que são estorno TEF, numa consulta só (E33 do M7). */
    fun expiresAtAll(refundIds: Collection<UUID>): Map<UUID, Instant>

    /**
     * Até [limit] devoluções `REQUESTED` de estorno TEF com o prazo vencido em [now], as mais vencidas primeiro (a
     * seleção do job `payments-tef-expiry`). Sem trava: quem vence trava e confere de novo.
     */
    fun overdue(
        now: Instant,
        limit: Int,
    ): List<UUID>

    /**
     * Se a intenção [intentId] tem um estorno TEF que o terminal aprovou depois de a devolução falhar (vencida ou
     * recusada): o dinheiro já saiu, e um novo estorno o devolveria duas vezes.
     */
    fun approvedAfterFailure(intentId: UUID): Boolean
}

/**
 * O estorno do cartão TEF (E25 do M7): o TEF não tem provedor a chamar, então a devolução fica `REQUESTED` até o
 * terminal reportar o resultado ou o prazo vencer. [expire] é o vencimento, chamado pelo job `payments-tef-expiry`.
 */
@Service
@Suppress("LongParameterList") // as portas do estorno TEF
class TefRefunds(
    private val store: TefRefundStore,
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val paymentRefunds: PaymentRefunds,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede o estorno de [amount] da intenção TEF [intentId] (ver `PaymentsApi.requestRefund`): confere, antes de
     * gravar, as recusas na ordem do contrato (intenção não confirmada; TEF desligado; estorno aprovado depois de a
     * devolução falhar, `PAYMENT_REFUND_NOT_SUPPORTED`; valor que não é o total do
     * confirmado, ou devolução não recusada já pedida; a corrida de dois cai no disponível, sob a trava do
     * [PaymentRefunds.request]) e grava a devolução e o prazo do reporte, `zeny.payments.tef.intent-validity` depois
     * do pedido. Sem cadência de verificação e sem pedido ao provedor: o TEF não tem provedor.
     */
    @Audited(PaymentsAudit.ORDER_REFUND)
    @Transactional
    fun request(
        intentId: PaymentIntentId,
        amount: Money,
    ): RefundView {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        if (intent.status != PaymentIntentStatus.SUCCEEDED) {
            refuse(
                PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED,
                "Só um pagamento confirmado pode ser devolvido.",
            )
        }
        if (!properties.tef.enabled) {
            refuse(
                PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED,
                "O cartão no terminal TEF não está ligado para estornar.",
            )
        }
        // Sob a trava da intenção (a ordem do reporte e do job): o aprovado tardio não corre com este pedido.
        checkNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        if (store.approvedAfterFailure(intentId.value)) {
            refuse(
                PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED,
                "O terminal já estornou este pagamento depois de o pedido falhar: registre o reembolso manual.",
            )
        }
        if (amount != intent.amount || refunds.committedAmount(intent.id) != Money.ZERO) {
            refuse(
                PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED,
                "O estorno de cartão é só do valor total do pagamento, uma vez.",
            )
        }
        val refund = paymentRefunds.request(intent.id, amount)
        audit.created(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        val expiresAt = refund.requestedAt + properties.tef.intentValidity
        store.add(refund.id, expiresAt, refund.requestedAt)
        return view(refund, expiresAt)
    }

    /** O estorno TEF [refundId] como está gravado; `null` se a devolução não é um estorno TEF. */
    @Transactional(readOnly = true)
    fun find(refundId: UUID): RefundView? {
        val expiresAt = store.expiresAt(refundId) ?: return null
        return refunds.refund(refundId)?.let { view(it, expiresAt) }
    }

    /** Os estornos TEF de [refundIds] como em [find], em duas consultas (E33 do M7); os que não são, de fora. */
    @Transactional(readOnly = true)
    fun findAll(refundIds: Collection<UUID>): Map<UUID, RefundView> {
        val expiresAt = store.expiresAtAll(refundIds)
        if (expiresAt.isEmpty()) return emptyMap()
        return refunds.refunds(expiresAt.keys).associate { it.id to view(it, expiresAt.getValue(it.id)) }
    }

    private fun refuse(
        code: ErrorCode,
        message: String,
    ): Nothing = throw BusinessRuleException(code, message)

    /**
     * Vence a devolução [refundId] se ela ainda está `REQUESTED` e com o prazo passado, com [EXPIRED_CODE] e o
     * [com.zeny.hotel.payments.PaymentRefundFailed] da devolução. Trava a intenção e depois a devolução (a ordem do
     * pedido e do reporte) e confere de novo sob a trava. Devolve se venceu agora; já final, de prazo futuro ou sem
     * prazo (não é estorno TEF), nada muda e devolve `false`. Auditada (ator: o sistema), com o retrato da devolução.
     */
    @Audited(PaymentsAudit.EXPIRE_TEF_REFUND)
    @Transactional
    fun expire(refundId: UUID): Boolean {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val intentId = refunds.refund(refundId)?.intentId
        intentId?.let { checkNotNull(intents.intentForUpdate(it)) { "Intenção de pagamento $it inexistente" } }
        val expiresAt = store.expiresAt(refundId)
        val refund = intentId?.let { refunds.refundForUpdate(refundId) }
        val overdue =
            expiresAt != null && expiresAt <= now && refund?.status == PaymentRefundStatus.REQUESTED
        if (!overdue) {
            audit.noChanges()
            return false
        }
        // A devolução é relida no fim: o retrato de depois é o que a recusa gravou.
        audit.track(PaymentsAudit.REFUND, refundId) { refunds.refund(refundId)?.auditState() }
        paymentRefunds.fail(refundId, EXPIRED_CODE, now)
        return true
    }

    /** As devoluções `REQUESTED` de prazo vencido em [now], até [limit] (ver [TefRefundStore.overdue]). */
    @Transactional(readOnly = true)
    fun overdue(
        now: Instant,
        limit: Int,
    ): List<UUID> = store.overdue(now, limit)

    /** O estorno TEF [refund] como a `PaymentsApi` o mostra, com o prazo [expiresAt] do reporte. */
    private fun view(
        refund: PaymentRefund,
        expiresAt: Instant,
    ): RefundView =
        RefundView(
            refundId = refund.id,
            intentId = refund.intentId,
            amount = refund.amount,
            status = RefundStatus.valueOf(refund.status.name),
            requestStatus = RefundRequestStatus.CLIENT_REPORT,
            failureCode = refund.failureCode,
            requestedAt = refund.requestedAt,
            settledAt = refund.succeededAt ?: refund.failedAt,
            expiresAt = expiresAt,
        )

    companion object {
        /** O código estável da devolução TEF vencida pelo job. */
        const val EXPIRED_CODE = "TEF_REFUND_EXPIRED"
    }
}
