// O nome do arquivo segue o plano (a persistência da conciliação); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationItemDraft
import com.zeny.hotel.payments.application.ReconciliationItemView
import com.zeny.hotel.payments.application.ReconciliationResolutionView
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationRunDraft
import com.zeny.hotel.payments.application.ReconciliationRunView
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.RecordedPayment
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A conciliação por SQL, na transação corrente (D7 da E05 do M7): `reconciliation_run`, `reconciliation_item` e
 * `reconciliation_resolution` só recebem `INSERT` (*append-only*, RN-03). Os candidatos do nosso lado (D5) são lidos
 * aqui: a intenção Pix `SUCCEEDED` pelo endToEndId e a transação de cartão `RECORDED`, com a marca de já conferida
 * (algum item `MATCHED`).
 */
@Suppress("TooManyFunctions") // a porta inteira da conciliação: os candidatos, a gravação e as leituras
@Component
class JdbcReconciliationStore(
    private val jdbc: JdbcClient,
) : ReconciliationStore {
    override fun candidates(
        provider: PaymentProviderCode,
        acquirer: String?,
        from: Instant,
        to: Instant,
    ): List<RecordedPayment> =
        if (provider == PaymentProviderCode.TEF) {
            tefSales(requireNotNull(acquirer) { "A conciliação do TEF exige o adquirente" }, from, to)
        } else {
            pixPayments(provider, from, to) + smartPosSales(provider, from, to)
        }

    private fun pixPayments(
        provider: PaymentProviderCode,
        from: Instant,
        to: Instant,
    ): List<RecordedPayment> =
        // A intenção `SUCCEEDED` sem endToEndId e sem venda de cartão (um Pix que o provedor confirmou sem ele) entra
        // com uma chave que nunca casa: vira PAYMENT_WITHOUT_TRANSACTION, pelo id da intenção.
        jdbc
            .sql(
                """
                SELECT id, COALESCE(end_to_end_id, 'intent:' || id) AS pix_key, amount, succeeded_at
                FROM payments.payment_intent
                WHERE provider = :provider AND status = 'SUCCEEDED'
                  AND (end_to_end_id IS NOT NULL
                       OR NOT EXISTS (SELECT 1 FROM payments.card_transaction c WHERE c.intent_id = payment_intent.id))
                  AND succeeded_at >= :from AND succeeded_at < :to
                ORDER BY succeeded_at, id
                """.trimIndent(),
            ).param("provider", provider.value)
            .param("from", from.atOffset(ZoneOffset.UTC))
            .param("to", to.atOffset(ZoneOffset.UTC))
            .query { rs, _ ->
                RecordedPayment(
                    ProviderTransactionKind.PIX,
                    rs.getString("pix_key"),
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    null,
                    Money.of(rs.getBigDecimal("amount")),
                    rs.instant("succeeded_at"),
                    null,
                    null,
                    tef = false,
                    acquirerAssigned = true,
                    alreadyReconciled = false,
                )
            }.list()

    private fun smartPosSales(
        provider: PaymentProviderCode,
        from: Instant,
        to: Instant,
    ): List<RecordedPayment> =
        jdbc
            .sql(
                "$CARD_SELECT WHERE mode = 'SMART_POS' AND acquirer = :acquirer AND source = 'PROVIDER' " +
                    "AND provider_payment_id IS NOT NULL AND $CARD_WINDOW ORDER BY reported_at, id",
            ).param("acquirer", provider.value)
            .param("from", from.atOffset(ZoneOffset.UTC))
            .param("to", to.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.card(rs.getString("provider_payment_id"), tef = false) }
            .list()

    private fun tefSales(
        acquirer: String,
        from: Instant,
        to: Instant,
    ): List<RecordedPayment> =
        jdbc
            .sql(
                "$CARD_SELECT WHERE mode = 'TEF' AND (acquirer = :acquirer OR acquirer IS NULL) " +
                    "AND nsu IS NOT NULL AND $CARD_WINDOW ORDER BY reported_at, id",
            ).param("acquirer", acquirer)
            .param("from", from.atOffset(ZoneOffset.UTC))
            .param("to", to.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.card(rs.getString("nsu"), tef = true) }
            .list()

    private fun ResultSet.card(
        key: String,
        tef: Boolean,
    ) = RecordedPayment(
        ProviderTransactionKind.CARD,
        key,
        checkNotNull(getObject("intent_id", UUID::class.java)),
        checkNotNull(getObject("id", UUID::class.java)),
        Money.of(getBigDecimal("amount")),
        instant("reported_at"),
        getString("terminal_id"),
        getString("authorization_code"),
        tef = tef,
        acquirerAssigned = getString("acquirer") != null,
        alreadyReconciled = getBoolean("reconciled"),
    )

    override fun add(
        run: ReconciliationRunDraft,
        items: List<ReconciliationItemDraft>,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO payments.reconciliation_run (id, provider, acquirer, include_unassigned, source,
                    statement_format, period_from, period_to, timezone, window_start, window_end, transaction_count,
                    out_of_scope_count, matched_count, divergence_count, executed_at, executed_by)
                VALUES (:id, :provider, :acquirer, :unassigned, :source, :format, :from, :to, :zone, :start, :end,
                    :transactions, :outOfScope, :matched, :divergences, :executedAt, :executedBy)
                """.trimIndent(),
            ).param("id", run.id)
            .param("provider", run.request.provider.value)
            .param("acquirer", run.request.acquirer, Types.VARCHAR)
            .param("unassigned", run.request.includeUnassigned)
            .param("source", run.source.name)
            .param("format", run.request.statementFormat, Types.VARCHAR)
            .param("from", run.request.from)
            .param("to", run.request.to)
            .param("zone", run.window.zone.id)
            .param("start", run.window.strictStart.atOffset(ZoneOffset.UTC))
            .param("end", run.window.strictEnd.atOffset(ZoneOffset.UTC))
            .param("transactions", run.transactionCount)
            .param("outOfScope", run.outOfScopeCount)
            .param("matched", run.matchedCount)
            .param("divergences", run.divergenceCount)
            .param("executedAt", run.executedAt.atOffset(ZoneOffset.UTC))
            .param("executedBy", run.executedBy?.value, Types.OTHER)
            .update()
        items.forEach { insert(run.id, it) }
    }

    private fun insert(
        runId: UUID,
        item: ReconciliationItemDraft,
    ) {
        val recorded = item.recorded
        val provider = item.provider
        jdbc
            .sql(
                """
                INSERT INTO payments.reconciliation_item (id, run_id, result, divergence_key, intent_id,
                    card_transaction_id, transaction_kind, provider_reference, provider_our_reference, provider_amount,
                    provider_occurred_at, recorded_amount, recorded_at)
                VALUES (:id, :run, :result, :key, :intent, :card, :kind, :reference, :ourReference, :providerAmount,
                    :occurredAt, :recordedAmount, :recordedAt)
                """.trimIndent(),
            ).param("id", item.id)
            .param("run", runId)
            .param("result", item.result.name)
            .param("key", item.divergenceKey, Types.VARCHAR)
            .param("intent", recorded?.intentId, Types.OTHER)
            .param("card", recorded?.cardTransactionId, Types.OTHER)
            .param("kind", item.kind.name)
            .param("reference", provider?.reference, Types.VARCHAR)
            .param("ourReference", provider?.ourReference, Types.VARCHAR)
            .param("providerAmount", provider?.amount?.amount, Types.NUMERIC)
            .param("occurredAt", provider?.occurredAt?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("recordedAmount", recorded?.amount?.amount, Types.NUMERIC)
            .param("recordedAt", recorded?.recordedAt?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .update()
    }

    override fun run(runId: UUID): ReconciliationRunView? =
        jdbc
            .sql("$RUN_SELECT WHERE id = :id")
            .param("id", runId)
            .query { rs, _ -> rs.run() }
            .optional()
            .orElse(null)

    override fun runs(
        after: UUID?,
        limit: Int,
    ): List<ReconciliationRunView> {
        val cursor = if (after == null) "" else " WHERE id < :after"
        var statement = jdbc.sql("$RUN_SELECT$cursor ORDER BY id DESC LIMIT :limit")
        if (after != null) statement = statement.param("after", after)
        return statement
            .param("limit", limit)
            .query { rs, _ -> rs.run() }
            .list()
    }

    override fun divergentItems(
        runId: UUID,
        after: UUID?,
        limit: Int,
    ): List<ReconciliationItemView> {
        val cursor = if (after == null) "" else " AND i.id < :after"
        val sql = "$ITEM_SELECT WHERE i.run_id = :run AND i.result <> 'MATCHED'$cursor ORDER BY i.id DESC LIMIT :limit"
        var statement = jdbc.sql(sql)
        if (after != null) statement = statement.param("after", after)
        return statement
            .param("run", runId)
            .param("limit", limit)
            .query { rs, _ -> rs.item() }
            .list()
    }

    override fun item(itemId: UUID): ReconciliationItemView? =
        jdbc
            .sql("$ITEM_SELECT WHERE i.id = :id")
            .param("id", itemId)
            .query { rs, _ -> rs.item() }
            .optional()
            .orElse(null)

    override fun runOfItem(itemId: UUID): ReconciliationRunView? =
        jdbc
            .sql("$RUN_SELECT WHERE id = (SELECT run_id FROM payments.reconciliation_item WHERE id = :id)")
            .param("id", itemId)
            .query { rs, _ -> rs.run() }
            .optional()
            .orElse(null)

    override fun itemsByOurReference(
        runId: UUID,
        ourReference: String,
    ): List<ReconciliationItemView> =
        jdbc
            .sql("$ITEM_SELECT WHERE i.run_id = :run AND i.provider_our_reference = :reference ORDER BY i.id")
            .param("run", runId)
            .param("reference", ourReference)
            .query { rs, _ -> rs.item() }
            .list()

    override fun lastJobDate(provider: PaymentProviderCode): LocalDate? =
        jdbc
            .sql(
                "SELECT max(period_to) FROM payments.reconciliation_run WHERE provider = :provider " +
                    "AND source = 'PROVIDER' AND executed_by IS NULL AND period_from = period_to",
            ).param("provider", provider.value)
            .query(LocalDate::class.java)
            .optional()
            .orElse(null)

    override fun addResolution(
        id: UUID,
        itemId: UUID,
        reason: String,
        resolvedBy: UserId,
        resolvedAt: Instant,
    ): ReconciliationResolutionView {
        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO payments.reconciliation_resolution (id, divergence_key, item_id, reason, resolved_by,
                        resolved_at)
                    SELECT :id, divergence_key, id, :reason, :by, :at FROM payments.reconciliation_item
                    WHERE id = :item AND divergence_key IS NOT NULL
                    """.trimIndent(),
                ).param("id", id)
                .param("reason", reason)
                .param("by", resolvedBy.value)
                .param("at", resolvedAt.atOffset(ZoneOffset.UTC))
                .param("item", itemId)
                .update()
        require(inserted == 1) { "Item $itemId inexistente ou sem divergência" }
        return ReconciliationResolutionView(id, itemId, reason, resolvedBy.value, resolvedAt)
    }

    private fun ResultSet.instant(column: String): Instant =
        checkNotNull(getObject(column, OffsetDateTime::class.java)).toInstant()

    private fun ResultSet.run() =
        ReconciliationRunView(
            checkNotNull(getObject("id", UUID::class.java)),
            PaymentProviderCode(getString("provider")),
            getString("acquirer"),
            ReconciliationSource.valueOf(getString("source")),
            getObject("period_from", LocalDate::class.java),
            getObject("period_to", LocalDate::class.java),
            instant("window_start"),
            instant("window_end"),
            getInt("transaction_count"),
            getInt("out_of_scope_count"),
            getInt("matched_count"),
            getInt("divergence_count"),
            instant("executed_at"),
        )

    private fun ResultSet.item(): ReconciliationItemView {
        val itemId = checkNotNull(getObject("id", UUID::class.java))
        val resolution =
            getObject("resolution_id", UUID::class.java)?.let {
                ReconciliationResolutionView(
                    it,
                    checkNotNull(getObject("resolution_item_id", UUID::class.java)),
                    getString("resolution_reason"),
                    checkNotNull(getObject("resolved_by", UUID::class.java)),
                    instant("resolved_at"),
                )
            }
        return ReconciliationItemView(
            itemId,
            ReconciliationResult.valueOf(getString("result")),
            getString("divergence_key"),
            getObject("intent_id", UUID::class.java),
            getObject("card_transaction_id", UUID::class.java),
            ProviderTransactionKind.valueOf(getString("transaction_kind")),
            getString("provider_reference"),
            getString("provider_our_reference"),
            getBigDecimal("provider_amount")?.let(Money::of),
            getObject("provider_occurred_at", OffsetDateTime::class.java)?.toInstant(),
            getBigDecimal("recorded_amount")?.let(Money::of),
            getObject("recorded_at", OffsetDateTime::class.java)?.toInstant(),
            resolution,
        )
    }

    private companion object {
        const val RUN_SELECT =
            "SELECT id, provider, acquirer, source, period_from, period_to, window_start, window_end, " +
                "transaction_count, out_of_scope_count, matched_count, divergence_count, executed_at " +
                "FROM payments.reconciliation_run"

        // `reconciled`: a venda já tem um item MATCHED em alguma execução (conferida, D6 e D8).
        const val CARD_SELECT =
            "SELECT id, intent_id, acquirer, nsu, provider_payment_id, authorization_code, terminal_id, amount, " +
                "reported_at, EXISTS (SELECT 1 FROM payments.reconciliation_item m " +
                "WHERE m.card_transaction_id = card_transaction.id AND m.result = 'MATCHED') AS reconciled " +
                "FROM payments.card_transaction"
        const val CARD_WINDOW =
            "outcome = 'RECORDED' AND kind IN ('SALE', 'CAPTURE') AND reported_at >= :from AND reported_at < :to"

        const val ITEM_SELECT =
            "SELECT i.id, i.result, i.divergence_key, i.intent_id, i.card_transaction_id, i.transaction_kind, " +
                "i.provider_reference, i.provider_our_reference, i.provider_amount, i.provider_occurred_at, " +
                "i.recorded_amount, i.recorded_at, r.id AS resolution_id, r.item_id AS resolution_item_id, " +
                "r.reason AS resolution_reason, r.resolved_by, r.resolved_at FROM payments.reconciliation_item i " +
                "LEFT JOIN payments.reconciliation_resolution r ON r.divergence_key = i.divergence_key"
    }
}
