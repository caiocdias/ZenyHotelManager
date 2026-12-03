// O nome do arquivo segue o plano (a persistência da resolução); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.HeldIntentAction
import com.zeny.hotel.payments.application.HeldIntentMethod
import com.zeny.hotel.payments.application.HeldIntentResolutionStore
import com.zeny.hotel.payments.application.HeldIntentResolutionView
import com.zeny.hotel.payments.application.HeldIntentView
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A resolução das intenções seguras por SQL, na transação corrente (D2 da E29 do M7): `held_intent_resolution` só
 * recebe `INSERT` (*append-only*, RN-03). A lista e o motivo da segura leem as divergências de confirmação que
 * seguram a intenção pendente (Pix) e o motivo da operação de terminal (Smart POS).
 */
@Component
class JdbcHeldIntentResolutionStore(
    private val jdbc: JdbcClient,
) : HeldIntentResolutionStore {
    override fun add(resolution: HeldIntentResolutionView) {
        jdbc
            .sql(
                """
                INSERT INTO payments.held_intent_resolution (id, intent_id, action, hold_reason, reconciliation_run_id,
                    reconciliation_item_id, reason, resolved_by, approved_by, resolved_at)
                VALUES (:id, :intent, :action, :holdReason, :run, :item, :reason, :resolvedBy, :approvedBy, :at)
                """.trimIndent(),
            ).param("id", resolution.id)
            .param("intent", resolution.intentId)
            .param("action", resolution.action.name)
            .param("holdReason", resolution.holdReason.name)
            .param("run", resolution.reconciliationRunId)
            .param("item", resolution.reconciliationItemId, Types.OTHER)
            .param("reason", resolution.reason)
            .param("resolvedBy", resolution.resolvedBy)
            .param("approvedBy", resolution.approvedBy, Types.OTHER)
            .param("at", resolution.resolvedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun of(intentId: UUID): HeldIntentResolutionView? =
        jdbc
            .sql(
                """
                SELECT r.id, r.intent_id, r.action, r.hold_reason, r.reconciliation_run_id, r.reconciliation_item_id,
                       r.reason, r.resolved_by, r.approved_by, r.resolved_at, i.status
                  FROM payments.held_intent_resolution r
                  JOIN payments.payment_intent i ON i.id = r.intent_id
                 WHERE r.intent_id = :intent
                """.trimIndent(),
            ).param("intent", intentId)
            .query { rs, _ ->
                HeldIntentResolutionView(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    intentId,
                    HeldIntentAction.valueOf(rs.getString("action")),
                    HeldReason.valueOf(rs.getString("hold_reason")),
                    checkNotNull(rs.getObject("reconciliation_run_id", UUID::class.java)),
                    rs.getObject("reconciliation_item_id", UUID::class.java),
                    rs.getString("reason"),
                    checkNotNull(rs.getObject("resolved_by", UUID::class.java)),
                    rs.getObject("approved_by", UUID::class.java),
                    checkNotNull(rs.getObject("resolved_at", OffsetDateTime::class.java)).toInstant(),
                    PaymentIntentStatus.valueOf(rs.getString("status")),
                )
            }.optional()
            .orElse(null)

    override fun pending(
        after: UUID?,
        limit: Int,
    ): List<HeldIntentView> {
        val cursor = if (after == null) "" else " WHERE h.id < :after"
        var statement =
            jdbc.sql(
                """
                SELECT h.id, h.provider, h.amount, h.created_at, h.expires_at, h.method, h.reason
                  FROM (
                    SELECT i.id, i.provider, i.amount, i.created_at, i.expires_at, 'PIX' AS method, d.kind AS reason
                      FROM payments.payment_intent i
                      JOIN LATERAL (SELECT x.kind FROM payments.confirmation_discrepancy x
                                     WHERE x.intent_id = i.id AND x.kind IN (:kinds)
                                     ORDER BY x.observed_at, x.id LIMIT 1) d ON true
                     WHERE i.status = 'PENDING'
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_resolution r WHERE r.intent_id = i.id)
                    UNION ALL
                    SELECT i.id, i.provider, i.amount, i.created_at, i.expires_at, 'SMART_POS', o.held_reason
                      FROM payments.payment_intent i
                      JOIN payments.terminal_operation o ON o.intent_id = i.id
                     WHERE i.status = 'PENDING' AND o.held_reason IS NOT NULL AND i.card_authorization_id IS NULL
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_resolution r WHERE r.intent_id = i.id)
                  ) h$cursor
                 ORDER BY h.id DESC LIMIT :limit
                """.trimIndent(),
            )
        if (after != null) statement = statement.param("after", after)
        return statement
            .param("kinds", PIX_HOLDING.map { it.name })
            .param("limit", limit)
            .query { rs, _ ->
                HeldIntentView(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    PaymentProviderCode(rs.getString("provider")),
                    HeldIntentMethod.valueOf(rs.getString("method")),
                    heldReason(rs.getString("method"), rs.getString("reason")),
                    Money.of(rs.getBigDecimal("amount")),
                    checkNotNull(rs.getObject("created_at", OffsetDateTime::class.java)).toInstant(),
                    rs.getObject("expires_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.list()
    }

    override fun pixHoldReason(intentId: UUID): HeldReason? =
        jdbc
            .sql(
                "SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :intent AND kind IN (:kinds) " +
                    "ORDER BY observed_at, id LIMIT 1",
            ).param("intent", intentId)
            .param("kinds", PIX_HOLDING.map { it.name })
            .query(String::class.java)
            .optional()
            .map { HeldReason.of(ConfirmationDiscrepancyKind.valueOf(it)) }
            .orElse(null)

    override fun smartPosHoldReason(intentId: UUID): HeldReason? =
        jdbc
            .sql(
                "SELECT o.held_reason FROM payments.terminal_operation o " +
                    "JOIN payments.payment_intent i ON i.id = o.intent_id " +
                    "WHERE o.intent_id = :intent AND i.card_authorization_id IS NULL",
            ).param("intent", intentId)
            .query(String::class.java)
            .optional()
            .map { HeldReason.valueOf(it) }
            .orElse(null)

    override fun observedEndToEndIds(
        intentId: UUID,
        kind: ConfirmationDiscrepancyKind,
    ): List<String> =
        jdbc
            .sql(
                "SELECT DISTINCT observed_end_to_end_id FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :intent AND kind = :kind",
            ).param("intent", intentId)
            .param("kind", kind.name)
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun heldReason(
        method: String,
        reason: String,
    ): HeldReason =
        if (method ==
            "PIX"
        ) {
            checkNotNull(HeldReason.of(ConfirmationDiscrepancyKind.valueOf(reason)))
        } else {
            HeldReason.valueOf(reason)
        }

    private companion object {
        val PIX_HOLDING: Set<ConfirmationDiscrepancyKind> = ConfirmationDiscrepancyKind.HOLDING_PENDING
    }
}
