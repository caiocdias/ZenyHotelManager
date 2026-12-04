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

    /** O provedor diz devolvida uma devolução já recusada (D3 da E16 do M7). */
    REFUNDED_AFTER_FAILURE,

    /** O provedor diz não feita uma devolução já confirmada (D3 da E16 do M7). */
    NOT_DONE_AFTER_SUCCESS,

    /**
     * O terminal TEF aprovou a venda com a intenção já final (`EXPIRED`, `FAILED` ou `SUCCEEDED` por outro NSU): a
     * transação de cartão fica gravada, sem segundo pagamento, para a conciliação (D3 da E03 do M7). Sem `endToEndId`.
     */
    CARD_APPROVED_AFTER_FINAL,

    /**
     * O provedor diz recusada ou removida uma intenção já confirmada (E39 do M7): a intenção não muda. Leva o valor e o
     * `endToEndId` da intenção (nulo no cartão); uma por intenção.
     */
    FAILED_AFTER_SUCCESS,

    /**
     * O terminal TEF reportou aprovado o mesmo terminal e NSU já gravados como recusa nesta intenção (E39 do M7, o c2
     * da E03): leva a transação recusada e o valor reportado, sem `endToEndId`; uma por transação.
     */
    CARD_APPROVED_AFTER_DECLINE,
    ;

    companion object {
        /**
         * Os tipos de uma devolução: a divergência leva a devolução (`refund_id`, obrigatório neles e nulo nos outros;
         * o banco repete a regra num `CHECK`). Não seguram a intenção.
         */
        val OF_REFUND: Set<ConfirmationDiscrepancyKind> = setOf(REFUNDED_AFTER_FAILURE, NOT_DONE_AFTER_SUCCESS)

        /**
         * Os tipos de uma transação de cartão: a divergência leva a transação (`card_transaction_id`, obrigatório nele
         * e nulo nos outros; o banco repete a regra num `CHECK`) e não tem `endToEndId`. Não seguram a intenção.
         */
        val OF_CARD: Set<ConfirmationDiscrepancyKind> = setOf(CARD_APPROVED_AFTER_FINAL, CARD_APPROVED_AFTER_DECLINE)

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
 * provedor; a intenção não muda. A de uma devolução ([ConfirmationDiscrepancyKind.OF_REFUND], D3 da E16 do M7) leva a
 * devolução [refundId], com o valor dela e o `endToEndId` da intenção; a de cartão ([ConfirmationDiscrepancyKind.OF_CARD],
 * D3 da E03 do M7) leva a transação [cardTransactionId], com o valor dela e sem `endToEndId` (nulo só nela); as outras,
 * nenhuma das duas.
 */
data class ConfirmationDiscrepancy(
    val id: UUID,
    val intentId: PaymentIntentId,
    val kind: ConfirmationDiscrepancyKind,
    val observedAmount: Money,
    val observedEndToEndId: String?,
    val observedAt: Instant,
    val refundId: UUID? = null,
    val cardTransactionId: UUID? = null,
) {
    init {
        require(observedAmount.isPositive()) { "Valor observado não positivo" }
        require(
            when (kind) {
                in ConfirmationDiscrepancyKind.OF_CARD -> {
                    observedEndToEndId == null
                }

                // A devolução da venda Smart POS (E24 do M7) e a recusa de um cartão confirmado não têm `endToEndId`.
                in ConfirmationDiscrepancyKind.OF_REFUND, ConfirmationDiscrepancyKind.FAILED_AFTER_SUCCESS -> {
                    observedEndToEndId?.let(PaymentIdentifiers::isEndToEndId)
                        ?: true
                }

                else -> {
                    observedEndToEndId != null && PaymentIdentifiers.isEndToEndId(observedEndToEndId)
                }
            },
        ) { "endToEndId observado ausente ou fora do padrão (só o cartão e a devolução de cartão não têm)" }
        require((kind in ConfirmationDiscrepancyKind.OF_REFUND) == (refundId != null)) {
            "Divergência de devolução sem a devolução, ou de confirmação com uma"
        }
        require((kind in ConfirmationDiscrepancyKind.OF_CARD) == (cardTransactionId != null)) {
            "Divergência de cartão sem a transação, ou de outro tipo com uma"
        }
    }

    companion object {
        @Suppress("LongParameterList") // os campos observados da divergência
        fun of(
            intentId: PaymentIntentId,
            kind: ConfirmationDiscrepancyKind,
            observedAmount: Money,
            observedEndToEndId: String,
            observedAt: Instant,
            refundId: UUID? = null,
        ) = ConfirmationDiscrepancy(
            UuidV7.generate(),
            intentId,
            kind,
            observedAmount,
            observedEndToEndId,
            observedAt,
            refundId,
        )

        /**
         * A divergência [kind] ([ConfirmationDiscrepancyKind.OF_REFUND]) da devolução [refundId], com o valor dela e o
         * `endToEndId` da intenção: nulo só na devolução da venda Smart POS (E24 do M7).
         */
        @Suppress("LongParameterList") // os campos observados da divergência
        fun ofRefund(
            intentId: PaymentIntentId,
            kind: ConfirmationDiscrepancyKind,
            observedAmount: Money,
            observedEndToEndId: String?,
            observedAt: Instant,
            refundId: UUID,
        ) = ConfirmationDiscrepancy(
            UuidV7.generate(),
            intentId,
            kind,
            observedAmount,
            observedEndToEndId,
            observedAt,
            refundId,
        )

        /**
         * A divergência de cartão da transação [cardTransactionId]: o aprovado tardio (D3 da E03 do M7) ou, com [kind]
         * `CARD_APPROVED_AFTER_DECLINE`, o aprovado sobre a recusa gravada (E39 do M7).
         */
        fun ofCard(
            intentId: PaymentIntentId,
            cardTransactionId: UUID,
            observedAmount: Money,
            observedAt: Instant,
            kind: ConfirmationDiscrepancyKind = ConfirmationDiscrepancyKind.CARD_APPROVED_AFTER_FINAL,
        ) = ConfirmationDiscrepancy(
            UuidV7.generate(),
            intentId,
            kind,
            observedAmount,
            null,
            observedAt,
            cardTransactionId = cardTransactionId,
        )

        /** A recusa do provedor sobre a intenção confirmada [intentId] (E39 do M7), com o valor e a prova dela. */
        fun failedAfterSuccess(
            intentId: PaymentIntentId,
            amount: Money,
            endToEndId: String?,
            observedAt: Instant,
        ) = ConfirmationDiscrepancy(
            UuidV7.generate(),
            intentId,
            ConfirmationDiscrepancyKind.FAILED_AFTER_SUCCESS,
            amount,
            endToEndId,
            observedAt,
        )
    }
}
