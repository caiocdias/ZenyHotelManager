// O nome do arquivo segue o plano (a persistência da resolução); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.HeldCardAuthorizationResolutionStore
import com.zeny.hotel.payments.application.HeldCardAuthorizationResolutionView
import com.zeny.hotel.payments.application.HeldCardAuthorizationView
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A resolução das pré-autorizações seguras por SQL, na transação corrente (E30 do M7):
 * `held_card_authorization_resolution` só recebe `INSERT` (*append-only*, RN-03); a marca de segura da linha do
 * terminal é tirada só se ainda é a que a resolução viu.
 */
@Component
class JdbcHeldCardAuthorizationResolutionStore(
    private val jdbc: JdbcClient,
) : HeldCardAuthorizationResolutionStore {
    override fun add(resolution: HeldCardAuthorizationResolutionView) {
        jdbc
            .sql(
                """
                INSERT INTO payments.held_card_authorization_resolution (id, authorization_id, action, hold_reason,
                    status_before, status_after, capture_intent_id, reconciliation_run_id, reconciliation_item_id,
                    reason, resolved_by, approved_by, resolved_at)
                VALUES (:id, :authorization, :action, :holdReason, :before, :after, :capture, :run, :item, :reason,
                    :resolvedBy, :approvedBy, :at)
                """.trimIndent(),
            ).param("id", resolution.id)
            .param("authorization", resolution.authorizationId)
            .param("action", resolution.action.name)
            .param("holdReason", resolution.holdReason.name)
            .param("before", resolution.statusBefore.name)
            .param("after", resolution.statusAfter.name)
            .param("capture", resolution.captureIntentId, Types.OTHER)
            .param("run", resolution.reconciliationRunId)
            .param("item", resolution.reconciliationItemId, Types.OTHER)
            .param("reason", resolution.reason)
            .param("resolvedBy", resolution.resolvedBy)
            .param("approvedBy", resolution.approvedBy, Types.OTHER)
            .param("at", resolution.resolvedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun pending(
        after: UUID?,
        limit: Int,
    ): List<HeldCardAuthorizationView> {
        val cursor = if (after == null) "" else " AND a.id < :after"
        var statement =
            jdbc.sql(
                """
                SELECT a.id, r.provider, t.held_reason, a.status, a.amount, a.created_at,
                       EXISTS (SELECT 1 FROM payments.payment_intent i
                                WHERE i.card_authorization_id = a.id AND i.status = 'PENDING') AS capture_in_progress,
                       a.status = 'AUTHORIZED' AND EXISTS (
                           SELECT 1 FROM payments.provider_request c
                            WHERE c.card_authorization_id = a.id
                              AND c.operation = 'CANCEL_TERMINAL_AUTHORIZATION') AS release_requested
                  FROM payments.terminal_authorization t
                  JOIN payments.card_authorization a ON a.id = t.authorization_id
                  JOIN payments.provider_request r
                    ON r.card_authorization_id = a.id AND r.operation = 'START_TERMINAL_AUTHORIZATION'
                 WHERE t.held_reason IS NOT NULL
                   AND a.status IN ('PENDING', 'AUTHORIZED', 'EXPIRED')$cursor
                 ORDER BY a.id DESC LIMIT :limit
                """.trimIndent(),
            )
        if (after != null) statement = statement.param("after", after)
        return statement
            .param("limit", limit)
            .query { rs, _ ->
                HeldCardAuthorizationView(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    PaymentProviderCode(rs.getString("provider")),
                    TerminalHoldReason.valueOf(rs.getString("held_reason")),
                    CardAuthorizationStatus.valueOf(rs.getString("status")),
                    Money.of(rs.getBigDecimal("amount")),
                    checkNotNull(rs.getObject("created_at", OffsetDateTime::class.java)).toInstant(),
                    rs.getBoolean("capture_in_progress"),
                    rs.getBoolean("release_requested"),
                )
            }.list()
    }

    override fun clearHold(
        authorizationId: CardAuthorizationId,
        reason: TerminalHoldReason,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET held_reason = NULL " +
                    "WHERE authorization_id = :authorization AND held_reason = :reason",
            ).param("authorization", authorizationId.value)
            .param("reason", reason.name)
            .update() == 1
}
