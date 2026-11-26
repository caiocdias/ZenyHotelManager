package com.zeny.hotel.billing.domain

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Pedido de reembolso integrado na conta (E17 do M7, D1): o que a recepção pediu para devolver, pelo provedor, de um
 * recebimento que entrou por ele (hoje só o Pix). Guarda o recebimento original ([paymentId]), a forma e a marca de
 * depósito dele (a linha de reembolso as repete), o valor, o [reason] (texto livre: vai à linha de reembolso, nunca à
 * trilha), a devolução do `payments` ([refundId], opaca), o turno e o operador de quem pediu e a aprovação de superior.
 * `billing.payment` só nasce da devolução confirmada (RN-03); este pedido é uma linha de fluxo mutável, só a situação
 * ([status]): `AWAITING_REFUND → RECORDED | UNALLOCATED | FAILED` pelo resultado da devolução ([markRecorded],
 * [markUnallocated], [markFailed]) e `UNALLOCATED → RECORDED` pela alocação manual ([markAllocated]), gravada por
 * `RefundRequestStore.save` com a trava da linha. Os dados do provedor não ficam aqui.
 */
@Suppress("LongParameterList") // os dados do pedido e a situação
class RefundRequest private constructor(
    val id: RefundRequestId,
    val folioId: FolioId,
    val paymentId: PaymentId,
    val method: PaymentMethod,
    val deposit: Boolean,
    val amount: Money,
    val reason: String,
    val refundId: UUID,
    val requestedShiftId: CashierShiftId,
    val requestedBy: UserId,
    val requestedAt: Instant,
    val approval: PostingApproval?,
    status: RefundRequestState,
    settledAt: Instant?,
    failureCode: String?,
    refundPaymentId: PaymentId?,
    val version: Long,
) {
    var status: RefundRequestState = status
        private set

    /** O instante da confirmação ou da recusa da devolução (o do evento); nulo enquanto `AWAITING_REFUND`. */
    var settledAt: Instant? = settledAt
        private set

    /** O código estável da recusa do provedor; só em `FAILED`. */
    var failureCode: String? = failureCode
        private set

    /** A linha de reembolso registrada; só em `RECORDED`. */
    var refundPaymentId: PaymentId? = refundPaymentId
        private set

    /** Se o pedido ainda espera o resultado da devolução (só então o resultado do `payments` o muda). */
    val awaitingRefund: Boolean get() = status == RefundRequestState.AWAITING_REFUND

    /**
     * A devolução foi confirmada em [settledAt] e registrada como [payment] num turno aberto e numa conta aberta
     * (`AWAITING_REFUND → RECORDED`). Fora de `AWAITING_REFUND` é erro de programação: quem confirma confere
     * [awaitingRefund] antes, com a linha travada.
     */
    fun markRecorded(
        payment: PaymentId,
        settledAt: Instant,
    ) {
        check(awaitingRefund) { "Pedido $id já não aguarda a devolução" }
        this.settledAt = settledAt
        refundPaymentId = payment
        status = RefundRequestState.RECORDED
    }

    /** A devolução foi confirmada em [settledAt] e não coube num turno aberto nem numa conta aberta. */
    fun markUnallocated(settledAt: Instant) {
        check(awaitingRefund) { "Pedido $id já não aguarda a devolução" }
        this.settledAt = settledAt
        status = RefundRequestState.UNALLOCATED
    }

    /** O provedor recusou a devolução em [settledAt], com o código estável [code] (`AWAITING_REFUND → FAILED`). */
    fun markFailed(
        code: String,
        settledAt: Instant,
    ) {
        check(awaitingRefund) { "Pedido $id já não aguarda a devolução" }
        this.settledAt = settledAt
        failureCode = code
        status = RefundRequestState.FAILED
    }

    /** Exige o pedido "a alocar"; em qualquer outra situação, `409 REFUND_REQUEST_NOT_UNALLOCATED`. */
    fun requireUnallocated() {
        if (status != RefundRequestState.UNALLOCATED) throw notUnallocated()
    }

    /**
     * A devolução "a alocar" foi registrada como [payment] pela alocação manual (`UNALLOCATED → RECORDED`); o instante
     * da confirmação continua o do evento. Fora de `UNALLOCATED`: `409 REFUND_REQUEST_NOT_UNALLOCATED`.
     */
    fun markAllocated(payment: PaymentId) {
        requireUnallocated()
        refundPaymentId = payment
        status = RefundRequestState.RECORDED
    }

    /**
     * Retrato da trilha: ids, forma, valor, depósito, situação e aprovação; sem o motivo (texto livre) e sem nada do
     * provedor.
     */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "folioId" to folioId.toString(),
            "paymentId" to paymentId.toString(),
            "method" to method.name,
            "amount" to amount.amount.toPlainString(),
            "deposit" to deposit,
            "refundId" to refundId.toString(),
            "requestedShiftId" to requestedShiftId.toString(),
            "requestedBy" to requestedBy.toString(),
            "approvalId" to approval?.approvalId?.toString(),
            "approvedBy" to approval?.approvedBy?.toString(),
            "status" to status.name,
            "failureCode" to failureCode,
            "refundPaymentId" to refundPaymentId?.toString(),
        )

    override fun toString(): String = "RefundRequest(id=$id, status=$status)"

    private fun notUnallocated() =
        ConflictException(
            BillingErrorCodes.REFUND_REQUEST_NOT_UNALLOCATED,
            "O pedido de reembolso não está a alocar: ainda aguarda a devolução, falhou ou já está registrado.",
        )

    companion object {
        /**
         * Um pedido novo, `AWAITING_REFUND`, da devolução [refundId] de [amount] do recebimento [original], pedido no
         * turno [shift] por [by], com o motivo já normalizado e a aprovação de superior, se houve.
         */
        @Suppress("LongParameterList") // os dados do pedido
        fun request(
            original: Payment,
            amount: Money,
            reason: String,
            refundId: UUID,
            shift: CashierShift,
            by: UserId,
            approval: PostingApproval?,
            now: Instant,
        ): RefundRequest =
            RefundRequest(
                RefundRequestId.new(),
                original.folioId,
                original.id,
                original.method,
                original.deposit,
                amount,
                reason,
                refundId,
                shift.id,
                by,
                now,
                approval,
                RefundRequestState.AWAITING_REFUND,
                null,
                null,
                null,
                0,
            )

        /** O pedido como está gravado (para a persistência). */
        @Suppress("LongParameterList") // as colunas da linha
        fun restore(
            id: RefundRequestId,
            folioId: FolioId,
            paymentId: PaymentId,
            method: PaymentMethod,
            deposit: Boolean,
            amount: Money,
            reason: String,
            refundId: UUID,
            requestedShiftId: CashierShiftId,
            requestedBy: UserId,
            requestedAt: Instant,
            approval: PostingApproval?,
            status: RefundRequestState,
            settledAt: Instant?,
            failureCode: String?,
            refundPaymentId: PaymentId?,
            version: Long,
        ): RefundRequest =
            RefundRequest(
                id,
                folioId,
                paymentId,
                method,
                deposit,
                amount,
                reason,
                refundId,
                requestedShiftId,
                requestedBy,
                requestedAt,
                approval,
                status,
                settledAt,
                failureCode,
                refundPaymentId,
                version,
            )
    }
}
