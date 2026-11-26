package com.zeny.hotel.billing

import com.zeny.hotel.shared.TypedId
import com.zeny.hotel.shared.UuidV7
import java.util.UUID

/** Id de um pagamento ou de um reembolso na conta (M3 E08). */
@JvmInline
value class PaymentId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): PaymentId = PaymentId(UuidV7.generate())
    }
}

/**
 * Tipo do registro de pagamento na conta (RF-CTA-06 e 15, M3 E08): o recebimento e a devolução vinculada a ele. No
 * contrato, nas respostas, é `x-extensible-enum`. A captura de uma caução (E09) é um `PAYMENT` vinculado à caução.
 */
enum class PaymentType {
    /** Recebimento (diminui o saldo da conta; entra no esperado do turno de quem recebe). */
    PAYMENT,

    /** Reembolso de um recebimento (aumenta o saldo; sai do esperado do turno de quem devolve, na mesma forma). */
    REFUND,
}

/** Id de um pedido de recebimento na conta (E15 do M7). */
@JvmInline
value class ReceiptRequestId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): ReceiptRequestId = ReceiptRequestId(UuidV7.generate())
    }
}

/**
 * Situação do pedido de recebimento (E15 do M7, D1): `AWAITING_PAYMENT → RECORDED | UNALLOCATED` e
 * `UNALLOCATED → RECORDED`. A cobrança vencida ou recusada não muda o pedido. No contrato, nas respostas, é
 * `x-extensible-enum`.
 */
enum class ReceiptRequestStatus {
    /** A cobrança foi pedida; o pagamento ainda não chegou. */
    AWAITING_PAYMENT,

    /** O pagamento chegou e não coube num turno aberto nem numa conta aberta: espera a alocação. */
    UNALLOCATED,

    /** O pagamento está registrado na conta (`billing.payment`). */
    RECORDED,
}

/** A situação da cobrança de um pedido de recebimento (a da intenção de pagamento). A lista pode crescer. */
enum class ReceiptChargeStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    EXPIRED,
}

/** A situação do envio da cobrança ao provedor. A lista pode crescer. */
enum class ReceiptChargeSending {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,
}
