package com.zeny.hotel.billing.domain

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * Pedido de recebimento na conta (E15 do M7, D1): o que a recepção pediu para receber de forma assíncrona, neutro
 * quanto à forma ([method], hoje só `PIX`), com a conta, o valor, a marca de depósito, o turno e o operador de quem
 * pediu e a intenção de pagamento ([paymentIntentId], opaca, do `payments`). `billing.payment` só nasce do pagamento
 * confirmado (RN-03); este pedido é uma linha de fluxo mutável, só a situação ([status]):
 * `AWAITING_PAYMENT → RECORDED | UNALLOCATED` pela confirmação ([markRecorded], [markUnallocated]) e
 * `UNALLOCATED → RECORDED` pela alocação manual ([markAllocated]), gravada por `ReceiptRequestStore.save` com a
 * trava da linha. Os dados do provedor (`txid`, copia-e-cola, validade) não ficam aqui.
 */
@Suppress("LongParameterList") // os dados do pedido e a situação
class ReceiptRequest private constructor(
    val id: ReceiptRequestId,
    val folioId: FolioId,
    val method: PaymentMethod,
    val paymentIntentId: UUID,
    val amount: Money,
    val deposit: Boolean,
    val requestedShiftId: CashierShiftId,
    val requestedBy: UserId,
    val requestedAt: Instant,
    status: ReceiptRequestStatus,
    confirmedAt: Instant?,
    paymentId: PaymentId?,
    val version: Long,
) {
    var status: ReceiptRequestStatus = status
        private set

    /** O instante da confirmação (o `succeededAt` do evento); nulo enquanto `AWAITING_PAYMENT`. */
    var confirmedAt: Instant? = confirmedAt
        private set

    /** O pagamento registrado; só em `RECORDED`. */
    var paymentId: PaymentId? = paymentId
        private set

    /** Se o pedido ainda espera a confirmação do pagamento (só então o `PaymentSucceeded` o muda). */
    val awaitingPayment: Boolean get() = status == ReceiptRequestStatus.AWAITING_PAYMENT

    /**
     * O pagamento chegou em [confirmedAt] e foi registrado como [payment] num turno aberto e numa conta aberta
     * (`AWAITING_PAYMENT → RECORDED`, pelo `PaymentSucceeded`). Fora de `AWAITING_PAYMENT` é erro de programação: quem
     * confirma confere [awaitingPayment] antes, com a linha travada.
     */
    fun markRecorded(
        payment: PaymentId,
        confirmedAt: Instant,
    ) {
        check(awaitingPayment) { "Pedido $id já não aguarda o pagamento" }
        this.confirmedAt = confirmedAt
        paymentId = payment
        status = ReceiptRequestStatus.RECORDED
    }

    /** O pagamento chegou em [confirmedAt] e não coube num turno aberto nem numa conta aberta. */
    fun markUnallocated(confirmedAt: Instant) {
        check(awaitingPayment) { "Pedido $id já não aguarda o pagamento" }
        this.confirmedAt = confirmedAt
        status = ReceiptRequestStatus.UNALLOCATED
    }

    /** Exige o pedido "a alocar"; em qualquer outra situação, `409 RECEIPT_REQUEST_NOT_UNALLOCATED`. */
    fun requireUnallocated() {
        if (status != ReceiptRequestStatus.UNALLOCATED) throw notUnallocated()
    }

    /**
     * O pagamento "a alocar" foi registrado como [payment] pela alocação manual (`UNALLOCATED → RECORDED`); o instante
     * da confirmação continua o do evento. Fora de `UNALLOCATED`: `409 RECEIPT_REQUEST_NOT_UNALLOCATED`.
     */
    fun markAllocated(payment: PaymentId) {
        requireUnallocated()
        paymentId = payment
        status = ReceiptRequestStatus.RECORDED
    }

    /**
     * O recebimento que o pedido vira: a forma, o valor e o depósito dele, sem troco, com as [references] da venda de
     * cartão aprovada (nenhuma no Pix).
     */
    fun draft(references: PaymentReferences = PaymentReferences()): PaymentDraft =
        PaymentDraft(method, amount, null, deposit, references)

    /** Se o pedido é de cartão (TEF): crédito ou débito. */
    val isCard: Boolean get() = method in PaymentReferences.CARD_METHODS

    /** Retrato da trilha: ids, forma, valor, depósito e situação; nada do provedor. */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "folioId" to folioId.toString(),
            "method" to method.name,
            "amount" to amount.amount.toPlainString(),
            "deposit" to deposit,
            "requestedShiftId" to requestedShiftId.toString(),
            "requestedBy" to requestedBy.toString(),
            "paymentIntentId" to paymentIntentId.toString(),
            "status" to status.name,
            "paymentId" to paymentId?.toString(),
        )

    override fun toString(): String = "ReceiptRequest(id=$id, status=$status)"

    private fun notUnallocated() =
        ConflictException(
            BillingErrorCodes.RECEIPT_REQUEST_NOT_UNALLOCATED,
            "O pedido de recebimento não está a alocar: ainda aguarda o pagamento ou já está registrado na conta.",
        )

    companion object {
        /** Um pedido novo, `AWAITING_PAYMENT`, da intenção [paymentIntentId] pedida no turno [shift] por [by]. */
        @Suppress("LongParameterList") // os dados do pedido
        fun request(
            folioId: FolioId,
            method: PaymentMethod,
            paymentIntentId: UUID,
            amount: Money,
            deposit: Boolean,
            shift: CashierShift,
            by: UserId,
            now: Instant,
        ): ReceiptRequest =
            ReceiptRequest(
                ReceiptRequestId.new(),
                folioId,
                method,
                paymentIntentId,
                amount,
                deposit,
                shift.id,
                by,
                now,
                ReceiptRequestStatus.AWAITING_PAYMENT,
                null,
                null,
                0,
            )

        /** O pedido como está gravado (para a persistência). */
        @Suppress("LongParameterList") // as colunas da linha
        fun restore(
            id: ReceiptRequestId,
            folioId: FolioId,
            method: PaymentMethod,
            paymentIntentId: UUID,
            amount: Money,
            deposit: Boolean,
            requestedShiftId: CashierShiftId,
            requestedBy: UserId,
            requestedAt: Instant,
            status: ReceiptRequestStatus,
            confirmedAt: Instant?,
            paymentId: PaymentId?,
            version: Long,
        ): ReceiptRequest =
            ReceiptRequest(
                id,
                folioId,
                method,
                paymentIntentId,
                amount,
                deposit,
                requestedShiftId,
                requestedBy,
                requestedAt,
                status,
                confirmedAt,
                paymentId,
                version,
            )
    }
}
