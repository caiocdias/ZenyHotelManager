package com.zeny.hotel.billing.domain

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import java.time.Instant
import java.util.UUID

/**
 * O pedido de caução por cartão integrada na conta (E04 do M7, D1): o vínculo da [folioId] com a pré-autorização do
 * `payments` ([cardAuthorizationId], opaca) e o [amount] pedido. Imutável (RN-03): a situação, a validade, o
 * capturado e o liberado são lidos do `payments`. O nome colide com `payments.CardAuthorizationRequest`, que o
 * serviço importa com alias.
 */
class CardAuthorizationRequest private constructor(
    val id: CardAuthorizationRequestId,
    val folioId: FolioId,
    val cardAuthorizationId: UUID,
    val amount: Money,
    val requestedBy: UserId,
    val requestedAt: Instant,
) {
    /** Retrato da trilha: só os vínculos e o valor; nenhum dado de cartão. */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "folioId" to folioId.toString(),
            "amount" to amount.amount.toPlainString(),
            "requestedBy" to requestedBy.toString(),
        )

    override fun toString(): String = "CardAuthorizationRequest(id=$id)"

    companion object {
        /** Um pedido novo da pré-autorização [cardAuthorizationId] pedido por [by]. */
        fun request(
            folioId: FolioId,
            cardAuthorizationId: UUID,
            amount: Money,
            by: UserId,
            now: Instant,
        ): CardAuthorizationRequest =
            CardAuthorizationRequest(CardAuthorizationRequestId.new(), folioId, cardAuthorizationId, amount, by, now)

        /** O pedido como está gravado (para a persistência). */
        @Suppress("LongParameterList") // as colunas da linha
        fun restore(
            id: CardAuthorizationRequestId,
            folioId: FolioId,
            cardAuthorizationId: UUID,
            amount: Money,
            requestedBy: UserId,
            requestedAt: Instant,
        ): CardAuthorizationRequest =
            CardAuthorizationRequest(id, folioId, cardAuthorizationId, amount, requestedBy, requestedAt)
    }
}
