// O nome do arquivo segue o plano (a persistência da transação de cartão); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.CardTransactionSource
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.application.CardTransactionStore
import com.zeny.hotel.payments.domain.CardTransaction
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * As transações de cartão por SQL, na transação corrente: `payments.card_transaction` só recebe `INSERT`
 * (*append-only*, RN-03). A venda do Smart POS leva o id do pagamento no adquirente (D7 da E18 do M7).
 */
@Component
class JdbcCardTransactionStore(
    private val jdbc: JdbcClient,
) : CardTransactionStore {
    override fun add(transaction: CardTransaction) {
        jdbc
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer, nsu,
                    authorization_code, brand, last4, amount, result, outcome, decline_code, reported_by, reported_at,
                    provider_payment_id)
                VALUES (:id, :intent, :mode, :kind, :source, :terminal, :acquirer, :nsu, :authorization, :brand,
                    :last4, :amount, :result, :outcome, :declineCode, :reportedBy, :reportedAt, :providerPayment)
                """.trimIndent(),
            ).param("id", transaction.id)
            .param("intent", transaction.intentId.value)
            .param("mode", transaction.mode.name)
            .param("kind", transaction.kind.name)
            .param("source", transaction.source.name)
            .param("terminal", transaction.terminalId)
            .param("acquirer", transaction.acquirer, Types.VARCHAR)
            .param("nsu", transaction.nsu, Types.VARCHAR)
            .param("authorization", transaction.authorizationCode, Types.VARCHAR)
            .param("brand", transaction.brand, Types.VARCHAR)
            .param("last4", transaction.last4, Types.CHAR)
            .param("amount", transaction.amount.amount)
            .param("result", transaction.result.name)
            .param("outcome", transaction.outcome.name)
            .param("declineCode", transaction.declineCode, Types.VARCHAR)
            .param("reportedBy", transaction.reportedBy?.value, Types.OTHER)
            .param("reportedAt", transaction.reportedAt.atOffset(ZoneOffset.UTC))
            .param("providerPayment", transaction.providerPaymentId, Types.VARCHAR)
            .update()
    }

    override fun lockPair(
        terminalId: String,
        nsu: String,
    ) {
        jdbc
            .sql("SELECT pg_advisory_xact_lock(hashtext('$PAIR_LOCK'), hashtext(:pair))")
            .param("pair", "$terminalId:$nsu")
            .query()
            .singleRow()
    }

    override fun find(
        terminalId: String,
        nsu: String,
        kind: CardTransactionKind,
    ): CardTransaction? =
        jdbc
            .sql("$SELECT WHERE terminal_id = :terminal AND nsu = :nsu AND kind = :kind")
            .param("terminal", terminalId)
            .param("nsu", nsu)
            .param("kind", kind.name)
            .query { rs, _ -> rs.transaction() }
            .optional()
            .orElse(null)

    override fun findByProviderPayment(
        providerPaymentId: String,
        kind: CardTransactionKind,
    ): CardTransaction? =
        jdbc
            .sql("$SELECT WHERE provider_payment_id = :payment AND kind = :kind")
            .param("payment", providerPaymentId)
            .param("kind", kind.name)
            .query { rs, _ -> rs.transaction() }
            .optional()
            .orElse(null)

    override fun ofIntents(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, List<CardTransaction>> {
        if (intentIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("$SELECT WHERE intent_id IN (:intents) ORDER BY reported_at, id")
            .param("intents", intentIds.map { it.value })
            .query { rs, _ -> rs.transaction() }
            .list()
            .groupBy { it.intentId }
    }

    private fun ResultSet.transaction() =
        CardTransaction(
            checkNotNull(getObject("id", UUID::class.java)),
            PaymentIntentId(checkNotNull(getObject("intent_id", UUID::class.java))),
            CardMode.valueOf(getString("mode")),
            CardTransactionKind.valueOf(getString("kind")),
            CardTransactionSource.valueOf(getString("source")),
            getString("terminal_id"),
            getString("acquirer"),
            getString("nsu"),
            getString("authorization_code"),
            getString("brand"),
            getString("last4"),
            Money.of(getBigDecimal("amount")),
            CardResult.valueOf(getString("result")),
            CardReportOutcome.valueOf(getString("outcome")),
            getString("decline_code"),
            getObject("reported_by", UUID::class.java)?.let(::UserId),
            checkNotNull(getObject("reported_at", OffsetDateTime::class.java)).toInstant(),
            getString("provider_payment_id"),
            getObject("reconciled_at", OffsetDateTime::class.java)?.toInstant(),
        )

    private companion object {
        const val SELECT =
            "SELECT id, intent_id, mode, kind, source, terminal_id, acquirer, nsu, authorization_code, brand, last4, " +
                "amount, result, outcome, decline_code, reported_by, reported_at, provider_payment_id, " +
                // A primeira execução da conciliação que casou a venda (D8 da E05 do M7), na mesma consulta.
                "(SELECT min(r.executed_at) FROM payments.reconciliation_item m " +
                "JOIN payments.reconciliation_run r ON r.id = m.run_id " +
                "WHERE m.card_transaction_id = card_transaction.id AND m.result = 'MATCHED') AS reconciled_at " +
                "FROM payments.card_transaction"
    }
}

/** O espaço da trava consultiva do par terminal + NSU (E33 do M7). */
private const val PAIR_LOCK = "payments.card-pair"
