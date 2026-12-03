package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.CardTransactionSource
import com.zeny.hotel.payments.CardTransactionView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import java.time.Instant
import java.util.UUID

/**
 * Uma transação de cartão como está gravada (D2 da E03 do M7; `payments.card_transaction`, *append-only*: a correção é
 * linha nova, RN-03): a do TEF, reportada pelo cliente ([of]), ou a do Smart POS, achada pela consulta ao provedor
 * ([ofProvider], D7 da E18 do M7), com o id do pagamento no adquirente ([providerPaymentId]) e sem NSU. Nunca o número
 * do cartão nem o CVV (RNF-10). O NSU, a autorização e o id do pagamento só ficam aqui; o `toString` e o retrato da
 * trilha não os mostram. [reconciledAt] é a primeira execução da conciliação que casou a venda (E05 do M7).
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
    val providerPaymentId: String?,
    val reconciledAt: Instant? = null,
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
            providerPaymentId,
            reconciledAt,
        )

    /**
     * O retrato da trilha: a intenção, o tipo, o terminal, o adquirente, o valor, o resultado e o que o reporte fez.
     * **Sem NSU, autorização, bandeira, 4 últimos nem id do pagamento**: só se eles existem.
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
            "hasProviderPaymentId" to (providerPaymentId != null),
        )

    override fun toString(): String = "CardTransaction(id=$id, intentId=$intentId, outcome=$outcome)"

    companion object {
        /** A transação [kind] do [report] para a intenção [intentId], com o [outcome] que o reporte teve. */
        @Suppress("LongParameterList") // o reporte, o que ele fez e quem o fez
        fun of(
            intentId: PaymentIntentId,
            kind: CardTransactionKind,
            report: CardReport,
            outcome: CardReportOutcome,
            reportedBy: UserId?,
            reportedAt: Instant,
        ) = CardTransaction(
            UuidV7.generate(),
            intentId,
            CardMode.TEF,
            kind,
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
            null,
        )

        /**
         * A venda aprovada do Smart POS que a consulta ao provedor achou (D5 e D7 da E18 do M7): no terminal do
         * [terminalAlias], pelo provedor [acquirer], com o id do pagamento no adquirente ([providerPaymentId]), o
         * valor, a bandeira, os 4 últimos e a autorização da [sale] (já nos formatos do M3), sem NSU e sem quem
         * reportou (é o sistema), com o [outcome] que a verificação teve (`RECORDED` ou `DISCREPANCY`). O [kind] é a
         * venda, ou a captura da pré-autorização Smart POS achada pela consulta (E26 do M7).
         */
        @Suppress("LongParameterList") // a venda do provedor e onde ela foi feita
        fun ofProvider(
            intentId: PaymentIntentId,
            terminalAlias: String,
            acquirer: PaymentProviderCode,
            providerPaymentId: String,
            sale: ProviderCardSale,
            outcome: CardReportOutcome,
            reportedAt: Instant,
            kind: CardTransactionKind = CardTransactionKind.SALE,
        ): CardTransaction {
            require(outcome != CardReportOutcome.DECLINED) { "A venda achada pelo provedor é sempre aprovada" }
            return CardTransaction(
                UuidV7.generate(),
                intentId,
                CardMode.SMART_POS,
                kind,
                CardTransactionSource.PROVIDER,
                terminalAlias,
                acquirer.value,
                null,
                sale.authorizationCode,
                sale.brand,
                sale.last4,
                sale.amount,
                CardResult.APPROVED,
                outcome,
                null,
                null,
                reportedAt,
                providerPaymentId,
            )
        }
    }
}

/**
 * O que a venda aprovada do Smart POS traz do provedor para a transação: o valor, a bandeira, os 4 últimos e a
 * autorização, já nos formatos do M3.
 */
data class ProviderCardSale(
    val amount: Money,
    val brand: String?,
    val last4: String?,
    val authorizationCode: String?,
)
