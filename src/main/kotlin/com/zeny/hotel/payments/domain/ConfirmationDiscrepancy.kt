package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import java.time.Instant
import java.util.UUID

/**
 * Por que uma observação de pagamento do provedor não casou com a intenção (D2 da E01 do M7). A lista cresce com a
 * conciliação (E05); o banco a repete num `CHECK`.
 */
enum class ConfirmationDiscrepancyKind {
    /** O valor pago difere do valor da intenção. */
    AMOUNT_MISMATCH,

    /** Pago depois de a intenção vencer (`EXPIRED`). */
    PAID_AFTER_EXPIRY,

    /** Pago depois de a intenção ser recusada (`FAILED`). */
    PAID_AFTER_FAILURE,

    /** Outro `endToEndId` para uma intenção já confirmada com outra prova. */
    DIFFERENT_END_TO_END_ID,

    /** O `endToEndId` já confirmou outra intenção: um pagamento só prova uma intenção (D8 da E02 do M7). */
    DUPLICATE_END_TO_END_ID,
    ;

    companion object {
        /**
         * Os tipos que seguram uma intenção ainda pendente (o dinheiro chegou, mas não a confirma): ela sai da
         * verificação automática e não vence, à espera da conciliação (E05). A seleção do job e o aviso do webhook
         * repetem a lista em SQL.
         */
        val HOLDING_PENDING: Set<ConfirmationDiscrepancyKind> = setOf(AMOUNT_MISMATCH, DUPLICATE_END_TO_END_ID)
    }
}

/**
 * Uma observação do provedor que não confirmou a intenção, guardada para a conciliação (E05): o motivo, o valor e o
 * `endToEndId` observados e o instante em que o servidor a recebeu. Fato *append-only* (RN-03), sem texto livre do
 * provedor; a intenção não muda.
 */
data class ConfirmationDiscrepancy(
    val id: UUID,
    val intentId: PaymentIntentId,
    val kind: ConfirmationDiscrepancyKind,
    val observedAmount: Money,
    val observedEndToEndId: String,
    val observedAt: Instant,
) {
    init {
        require(observedAmount.isPositive()) { "Valor observado não positivo" }
        require(PaymentIdentifiers.isEndToEndId(observedEndToEndId)) { "endToEndId observado fora do padrão" }
    }

    companion object {
        fun of(
            intentId: PaymentIntentId,
            kind: ConfirmationDiscrepancyKind,
            observedAmount: Money,
            observedEndToEndId: String,
            observedAt: Instant,
        ) = ConfirmationDiscrepancy(UuidV7.generate(), intentId, kind, observedAmount, observedEndToEndId, observedAt)
    }
}
