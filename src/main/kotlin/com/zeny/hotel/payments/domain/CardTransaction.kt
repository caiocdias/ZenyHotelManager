package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.CardTransactionSource
import com.zeny.hotel.payments.CardTransactionView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import java.time.Instant
import java.util.UUID

/**
 * Uma transação de cartão do TEF como está gravada (D2 da E03 do M7; `payments.card_transaction`, *append-only*: a
 * correção é linha nova, RN-03). Nunca o número do cartão nem o CVV (RNF-10). O NSU e a autorização, normalizados pelo
 * [CardReport], só ficam aqui; o `toString` e o retrato da trilha não os mostram.
 */
@Suppress("LongParameterList") // as colunas da transação
data class CardTransaction(
    val id: UUID,
    val intentId: PaymentIntentId,
    val mode: CardMode,
    val kind: CardTransactionKind,
    val source: CardTransactionSource,
    val terminalId: String,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val amount: Money,
    val result: CardResult,
    val outcome: CardReportOutcome,
    val declineCode: String?,
    val reportedBy: UserId?,
    val reportedAt: Instant,
) {
    /**
     * Se o [report] repete esta transação (o mesmo terminal e NSU já casaram): os mesmos dados, nenhum a mais nem a
     * menos. É o que torna o reporte idempotente; qualquer diferença é conflito.
     */
    fun repeatedBy(report: CardReport): Boolean =
        terminalId == report.terminalId &&
            acquirer == report.acquirer &&
            nsu == report.nsu &&
            authorizationCode == report.authorizationCode &&
            brand == report.brand &&
            last4 == report.last4 &&
            amount == report.amount &&
            (result == CardResult.APPROVED) == report.approved &&
            declineCode == report.declineCode

    fun view() =
        CardTransactionView(
            id,
            intentId,
            mode,
            kind,
            source,
            terminalId,
            acquirer,
            nsu,
            authorizationCode,
            brand,
            last4,
            amount,
            result,
            outcome,
            declineCode,
            reportedAt,
        )

    /**
     * O retrato da trilha: a intenção, o tipo, o terminal, o adquirente, o valor, o resultado e o que o reporte fez.
     * **Sem NSU, autorização, bandeira nem 4 últimos**: só se eles existem.
     */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "intentId" to intentId.value.toString(),
            "mode" to mode.name,
            "kind" to kind.name,
            "terminalId" to terminalId,
            "acquirer" to acquirer,
            "amount" to amount.amount.toPlainString(),
            "result" to result.name,
            "outcome" to outcome.name,
            "declineCode" to declineCode,
            "hasNsu" to (nsu != null),
            "hasAuthorizationCode" to (authorizationCode != null),
        )

    override fun toString(): String = "CardTransaction(id=$id, intentId=$intentId, outcome=$outcome)"

    companion object {
        /** A transação do [report] para a intenção [intentId], com o [outcome] que o reporte teve. */
        fun of(
            intentId: PaymentIntentId,
            report: CardReport,
            outcome: CardReportOutcome,
            reportedBy: UserId?,
            reportedAt: Instant,
        ) = CardTransaction(
            UuidV7.generate(),
            intentId,
            CardMode.TEF,
            CardTransactionKind.SALE,
            CardTransactionSource.CLIENT_REPORT,
            report.terminalId,
            report.acquirer,
            report.nsu,
            report.authorizationCode,
            report.brand,
            report.last4,
            report.amount,
            if (report.approved) CardResult.APPROVED else CardResult.DECLINED,
            outcome,
            report.declineCode,
            reportedBy,
            reportedAt,
        )
    }
}
