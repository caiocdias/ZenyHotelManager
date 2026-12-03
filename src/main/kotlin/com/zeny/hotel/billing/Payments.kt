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

/** Id de um pedido de reembolso integrado na conta (E17 do M7). */
@JvmInline
value class RefundRequestId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): RefundRequestId = RefundRequestId(UuidV7.generate())
    }
}

/**
 * Situação do pedido de reembolso (E17 do M7, D1): `AWAITING_REFUND → RECORDED | UNALLOCATED | FAILED` e
 * `UNALLOCATED → RECORDED`. O `payments` tem um `RefundRequestStatus` com outro sentido (o envio ao provedor). No
 * contrato, nas respostas, é `x-extensible-enum`.
 */
enum class RefundRequestState {
    /** A devolução foi pedida ao provedor; o resultado ainda não chegou. */
    AWAITING_REFUND,

    /** A devolução foi confirmada e não coube num turno aberto nem numa conta aberta: espera a alocação. */
    UNALLOCATED,

    /** A devolução está registrada na conta (a linha de reembolso em `billing.payment`). */
    RECORDED,

    /** O provedor recusou a devolução: nada foi devolvido e o valor volta ao reembolsável. */
    FAILED,
}

/** A situação da devolução no provedor (a do `payments`). A lista pode crescer. */
enum class RefundProviderStatus {
    REQUESTED,
    SUCCEEDED,
    FAILED,
}

/**
 * A situação do envio da devolução ao provedor. A lista pode crescer. [CLIENT_REPORT] é o estorno do cartão TEF (E25 do
 * M7): nada é enviado, o terminal estorna e o cliente reporta o resultado.
 */
enum class RefundSending {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,
    CLIENT_REPORT,
}

/**
 * Como o cartão é passado (o espelho do `CardMode` do `payments`; a lista pode crescer): no terminal TEF do hotel, ou
 * num terminal Smart POS pelo provedor do adquirente (E22 do M7).
 */
enum class CardMode {
    TEF,
    SMART_POS,
}

/**
 * Se a venda de cartão foi conferida contra a fonte do adquirente (E03 do M7, H14 b): [UNVERIFIED] é a venda reportada
 * pelo cliente e ainda não conciliada; [PROVIDER_CONFIRMED], a venda do Smart POS confirmada pela consulta ao provedor
 * do adquirente (E22 do M7). [RECONCILED], a venda do TEF que a conciliação casou com a transação do adquirente (E05
 * do M7). A lista pode crescer.
 */
enum class CardVerification {
    UNVERIFIED,
    PROVIDER_CONFIRMED,
    RECONCILED,
}

/** O que o reporte do terminal fez (o espelho do `CardReportOutcome` do `payments`; a lista pode crescer). */
enum class CardReportOutcome {
    RECORDED,
    DISCREPANCY,
    DECLINED,
}

/** Id de um pedido de caução por cartão integrada na conta (E04 do M7). */
@JvmInline
value class CardAuthorizationRequestId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): CardAuthorizationRequestId = CardAuthorizationRequestId(UuidV7.generate())
    }
}

/**
 * A situação da pré-autorização de um pedido de caução integrada (o espelho do `CardAuthorizationStatus` do `payments`;
 * a lista pode crescer): `PENDING → AUTHORIZED | DECLINED | EXPIRED` e `AUTHORIZED → CAPTURED | RELEASED | EXPIRED`.
 */
enum class CardAuthorizationRequestStatus {
    PENDING,
    AUTHORIZED,
    DECLINED,
    EXPIRED,
    CAPTURED,
    RELEASED,
}
