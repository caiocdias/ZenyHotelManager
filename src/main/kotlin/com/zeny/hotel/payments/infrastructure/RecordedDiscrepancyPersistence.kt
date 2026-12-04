// O nome do arquivo segue o plano (a persistência das divergências gravadas); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.RecordedDiscrepancyLink
import com.zeny.hotel.payments.application.RecordedDiscrepancyResolutionView
import com.zeny.hotel.payments.application.RecordedDiscrepancySource
import com.zeny.hotel.payments.application.RecordedDiscrepancyStore
import com.zeny.hotel.payments.application.RecordedDiscrepancyView
import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * As divergências gravadas por SQL (E31 do M7): a união das três fontes, cada uma com o item da conciliação que a cobre
 * e a resolução, numa consulta só (sem consulta por linha). `recorded_discrepancy_resolution` só recebe `INSERT`
 * (*append-only*, RN-03).
 *
 * A ligação ao item ([LINK]) é o item da execução mais recente que traz a divergência por uma destas chaves, cada uma
 * por índice: a intenção, a venda de cartão, o `endToEndId` observado (Pix), o NSU ou o id do pagamento no adquirente
 * (cartão) e a nossa referência (`txid`, `external_reference` da intenção ou `terminal_ref` da pré-autorização Smart
 * POS).
 */
@Component
class JdbcRecordedDiscrepancyStore(
    private val jdbc: JdbcClient,
) : RecordedDiscrepancyStore {
    override fun list(
        resolved: Boolean?,
        after: UUID?,
        limit: Int,
    ): List<RecordedDiscrepancyView> {
        val filters =
            listOfNotNull(
                after?.let { "d.id < :after" },
                resolved?.let { if (it) "res.id IS NOT NULL" else "res.id IS NULL" },
            )
        val where = if (filters.isEmpty()) "" else "WHERE " + filters.joinToString(" AND ")
        var statement = jdbc.sql("$SELECT $where ORDER BY d.id DESC LIMIT :limit")
        if (after != null) statement = statement.param("after", after)
        return statement.param("limit", limit).query { rs, _ -> rs.view() }.list()
    }

    override fun find(
        source: RecordedDiscrepancySource,
        id: UUID,
    ): RecordedDiscrepancyView? =
        jdbc
            .sql("$SELECT WHERE d.source = :source AND d.id = :id")
            .param("source", source.name)
            .param("id", id)
            .query { rs, _ -> rs.view() }
            .optional()
            .orElse(null)

    override fun addResolution(
        source: RecordedDiscrepancySource,
        discrepancyId: UUID,
        resolution: RecordedDiscrepancyResolutionView,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO payments.recorded_discrepancy_resolution (id, source, discrepancy_id,
                    reconciliation_item_id, reason, resolved_by, resolved_at)
                VALUES (:id, :source, :discrepancy, :item, :reason, :by, :at)
                """.trimIndent(),
            ).param("id", resolution.id)
            .param("source", source.name)
            .param("discrepancy", discrepancyId)
            .param("item", resolution.reconciliationItemId)
            .param("reason", resolution.reason)
            .param("by", resolution.resolvedBy)
            .param("at", resolution.resolvedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    private fun ResultSet.view(): RecordedDiscrepancyView {
        val link =
            uuid("link_item_id")?.let {
                RecordedDiscrepancyLink(
                    checkNotNull(uuid("link_run_id")),
                    it,
                    ReconciliationResult.valueOf(getString("link_result")),
                    instant("link_executed_at"),
                )
            }
        val resolution =
            uuid("resolution_id")?.let {
                RecordedDiscrepancyResolutionView(
                    it,
                    checkNotNull(uuid("resolution_item_id")),
                    getString("resolution_reason"),
                    checkNotNull(uuid("resolved_by")),
                    instant("resolved_at"),
                )
            }
        return RecordedDiscrepancyView(
            source = RecordedDiscrepancySource.valueOf(getString("source")),
            id = checkNotNull(uuid("id")),
            kind = getString("kind"),
            intentId = uuid("intent_id"),
            refundId = uuid("refund_id"),
            cardTransactionId = uuid("card_transaction_id"),
            cardAuthorizationId = uuid("card_authorization_id"),
            amount = Money.of(getBigDecimal("amount")),
            observedAt = instant("observed_at"),
            reconciliation = link,
            resolution = resolution,
        )
    }

    private fun ResultSet.uuid(column: String): UUID? = getObject(column, UUID::class.java)

    private fun ResultSet.instant(column: String): Instant =
        checkNotNull(getObject(column, OffsetDateTime::class.java)).toInstant()

    private companion object {
        /** As três fontes com as chaves da ligação (nulas quando a fonte não as tem). */
        val DISCREPANCIES =
            """
            SELECT 'CONFIRMATION' AS source, c.id, c.kind, c.intent_id, c.refund_id, c.card_transaction_id,
                   CAST(NULL AS UUID) AS card_authorization_id, c.observed_amount AS amount, c.observed_at,
                   c.observed_end_to_end_id AS end_to_end_id, i.provider_reference AS our_reference,
                   t.nsu, t.provider_payment_id AS payment_id
              FROM payments.confirmation_discrepancy c
              JOIN payments.payment_intent i ON i.id = c.intent_id
              LEFT JOIN payments.card_transaction t ON t.id = c.card_transaction_id
            UNION ALL
            SELECT 'CARD_AUTHORIZATION_REPORT', r.id, r.kind, CAST(NULL AS UUID), CAST(NULL AS UUID),
                   CAST(NULL AS UUID), r.authorization_id, r.amount, r.reported_at, CAST(NULL AS VARCHAR),
                   ta.terminal_ref, r.nsu, a.provider_payment_id
              FROM payments.card_authorization_report r
              JOIN payments.card_authorization a ON a.id = r.authorization_id
              LEFT JOIN payments.terminal_authorization ta ON ta.authorization_id = r.authorization_id
             WHERE r.outcome = 'DISCREPANCY'
            UNION ALL
            SELECT 'TEF_REFUND_REPORT', r.id, 'REFUND', f.intent_id, r.refund_id, CAST(NULL AS UUID),
                   CAST(NULL AS UUID), r.amount, r.reported_at, CAST(NULL AS VARCHAR), CAST(NULL AS VARCHAR), r.nsu,
                   CAST(NULL AS VARCHAR)
              FROM payments.tef_refund_report r
              JOIN payments.refund f ON f.id = r.refund_id
             WHERE r.outcome = 'DISCREPANCY'
            """.trimIndent()

        /**
         * O item mais recente que traz a divergência por alguma das chaves (cada ramo pelo seu índice); na mesma
         * execução, o que a traz por uma chave da observação (venda, `endToEndId`, NSU, id do pagamento, nossa
         * referência) vem antes do que só é da mesma intenção.
         */
        val LINK =
            """
            SELECT k.id AS item_id, k.run_id, k.result, run.executed_at
              FROM (SELECT ri.id, ri.run_id, ri.result, 2 AS rank FROM payments.reconciliation_item ri
                     WHERE ri.intent_id = d.intent_id
                    UNION ALL
                    SELECT ri.id, ri.run_id, ri.result, 1 FROM payments.reconciliation_item ri
                     WHERE ri.card_transaction_id = d.card_transaction_id
                    UNION ALL
                    SELECT ri.id, ri.run_id, ri.result, 1 FROM payments.reconciliation_item ri
                     WHERE ri.transaction_kind = 'PIX' AND ri.provider_reference = d.end_to_end_id
                    UNION ALL
                    SELECT ri.id, ri.run_id, ri.result, 1 FROM payments.reconciliation_item ri
                     WHERE ri.transaction_kind = 'CARD' AND ri.provider_reference IN (d.nsu, d.payment_id)
                    UNION ALL
                    SELECT ri.id, ri.run_id, ri.result, 1 FROM payments.reconciliation_item ri
                     WHERE ri.provider_our_reference = d.our_reference) k
              JOIN payments.reconciliation_run run ON run.id = k.run_id
             ORDER BY run.executed_at DESC, k.rank, k.id DESC
             LIMIT 1
            """.trimIndent()

        val SELECT =
            """
            SELECT d.source, d.id, d.kind, d.intent_id, d.refund_id, d.card_transaction_id, d.card_authorization_id,
                   d.amount, d.observed_at,
                   link.item_id AS link_item_id, link.run_id AS link_run_id, link.result AS link_result,
                   link.executed_at AS link_executed_at,
                   res.id AS resolution_id, res.reconciliation_item_id AS resolution_item_id,
                   res.reason AS resolution_reason, res.resolved_by, res.resolved_at
              FROM ($DISCREPANCIES) d
              LEFT JOIN LATERAL ($LINK) link ON TRUE
              LEFT JOIN payments.recorded_discrepancy_resolution res
                ON res.source = d.source AND res.discrepancy_id = d.id
            """.trimIndent()
    }
}
