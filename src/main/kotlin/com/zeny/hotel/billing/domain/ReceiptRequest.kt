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
 * `AWAITING_PAYMENT → RECORDED | UNALLOCATED` e `UNALLOCATED → RECORDED`, gravada por `ReceiptRequestStore.save` com
 * a trava da linha. Os dados do provedor (`txid`, copia-e-cola,
 * validade) não ficam aqui.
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

    /**
     * O pagamento [payment] foi registrado. De `AWAITING_PAYMENT`, o [confirmedAt] (o instante da confirmação) é
     * obrigatório; de `UNALLOCATED`, o pedido já o tem. Já `RECORDED`: `409 RECEIPT_REQUEST_NOT_UNALLOCATED`.
     */
    fun markRecorded(
        payment: PaymentId,
        confirmedAt: Instant? = null,
    ) {
        if (status == ReceiptRequestStatus.RECORDED) throw notUnallocated()
        this.confirmedAt = this.confirmedAt ?: requireNotNull(confirmedAt) { "Confirmação sem instante" }
        paymentId = payment
        status = ReceiptRequestStatus.RECORDED
    }

    /** O pagamento chegou em [confirmedAt] e não coube num turno aberto nem numa conta aberta. */
    fun markUnallocated(confirmedAt: Instant) {
        check(status == ReceiptRequestStatus.AWAITING_PAYMENT) { "Pedido $id já não aguarda o pagamento" }
        this.confirmedAt = confirmedAt
        status = ReceiptRequestStatus.UNALLOCATED
    }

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
            "O pedido de recebimento já está registrado na conta.",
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
