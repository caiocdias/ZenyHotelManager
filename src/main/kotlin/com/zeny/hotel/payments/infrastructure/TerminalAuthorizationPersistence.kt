// O nome do arquivo segue o plano (a persistência da pré-autorização no terminal); a classe segue o padrão
// `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.NewTerminalAuthorizationRow
import com.zeny.hotel.payments.application.TerminalAuthorizationRecord
import com.zeny.hotel.payments.application.TerminalAuthorizationStore
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * As pré-autorizações Smart POS por SQL, na transação corrente (D6 da E23 do M7): `payments.terminal_authorization`
 * nasce com a pré-autorização; o apelido, o id do terminal e a criação nunca mudam (o banco recusa); a cadência, o
 * aviso, a última situação vista e o motivo de estar segura mudam por `UPDATE`.
 */
@Component
class JdbcTerminalAuthorizationStore(
    private val jdbc: JdbcClient,
    private val properties: PaymentsProperties,
) : TerminalAuthorizationStore {
    override fun add(row: NewTerminalAuthorizationRow) {
        jdbc
            .sql(
                """
                INSERT INTO payments.terminal_authorization
                    (authorization_id, terminal_alias, terminal_ref, next_check_at, checks, created_at)
                VALUES (:authorization, :alias, :ref, :nextCheckAt, 0, :createdAt)
                """.trimIndent(),
            ).param("authorization", row.authorizationId.value)
            .param("alias", row.terminalAlias)
            .param("ref", row.terminalRef)
            .param("nextCheckAt", row.nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("createdAt", row.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun find(authorizationId: CardAuthorizationId): TerminalAuthorizationRecord? =
        jdbc
            .sql(
                """
                SELECT t.terminal_alias, t.terminal_ref, r.id, r.status, t.requested_at, t.last_state, t.last_final,
                       t.held_reason
                  FROM payments.terminal_authorization t
                  JOIN payments.provider_request r
                    ON r.card_authorization_id = t.authorization_id AND r.operation = 'START_TERMINAL_AUTHORIZATION'
                 WHERE t.authorization_id = :authorization
                """.trimIndent(),
            ).param("authorization", authorizationId.value)
            .query { rs, _ ->
                TerminalAuthorizationRecord(
                    authorizationId,
                    rs.getString("terminal_alias"),
                    rs.getString("terminal_ref"),
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    ProviderRequestStatus.valueOf(rs.getString("status")),
                    rs.getObject("requested_at", OffsetDateTime::class.java)?.toInstant(),
                    rs.getString("last_state")?.let(TerminalOperationState::valueOf),
                    rs.getObject("last_final") as Boolean?,
                    rs.getString("held_reason")?.let(TerminalHoldReason::valueOf),
                )
            }.optional()
            .orElse(null)

    override fun recordCheck(
        authorizationId: CardAuthorizationId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    ) {
        jdbc
            .sql(
                """
                UPDATE payments.terminal_authorization
                   SET checks = checks + 1, next_check_at = :nextCheckAt,
                       requested_at = CASE WHEN CAST(:served AS boolean) AND requested_at <= :startedAt THEN NULL
                                           ELSE requested_at END
                 WHERE authorization_id = :authorization
                """.trimIndent(),
            ).param("nextCheckAt", nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("served", served)
            .param("startedAt", startedAt.atOffset(ZoneOffset.UTC))
            .param("authorization", authorizationId.value)
            .update()
    }

    override fun recordState(
        authorizationId: CardAuthorizationId,
        state: TerminalOperationState,
        final: Boolean,
    ) {
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET last_state = :state, last_final = :final " +
                    "WHERE authorization_id = :authorization",
            ).param("state", state.name)
            .param("final", final)
            .param("authorization", authorizationId.value)
            .update()
    }

    override fun clearRequested(
        authorizationId: CardAuthorizationId,
        before: Instant,
    ) {
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET requested_at = NULL " +
                    "WHERE authorization_id = :authorization AND requested_at <= :before",
            ).param("authorization", authorizationId.value)
            .param("before", before.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun scheduleCheck(
        authorizationId: CardAuthorizationId,
        at: Instant,
    ) {
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET next_check_at = :at " +
                    "WHERE authorization_id = :authorization",
            ).param("at", at.atOffset(ZoneOffset.UTC))
            .param("authorization", authorizationId.value)
            .update()
    }

    override fun hold(
        authorizationId: CardAuthorizationId,
        reason: TerminalHoldReason,
        exhaustedRequest: UUID?,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET held_reason = :reason " +
                    "WHERE authorization_id = :authorization AND held_reason IS NULL" +
                    (if (exhaustedRequest != null) EXHAUSTED_REQUEST_CONDITION else ""),
            ).param("reason", reason.name)
            .param("authorization", authorizationId.value)
            .param("request", exhaustedRequest, Types.OTHER)
            .update() == 1

    override fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
        lateSince: Instant,
    ): List<CardAuthorizationId> =
        jdbc
            .sql(
                """
                SELECT t.authorization_id
                  FROM payments.terminal_authorization t
                  JOIN payments.card_authorization a ON a.id = t.authorization_id
                  JOIN payments.provider_request r
                    ON r.card_authorization_id = t.authorization_id AND r.operation = 'START_TERMINAL_AUTHORIZATION'
                 WHERE t.next_check_at <= :now
                   AND t.held_reason IS NULL
                   AND ((a.status = 'PENDING'
                         AND (CAST(:polling AS boolean) OR t.requested_at IS NOT NULL OR a.report_expires_at <= :now))
                        OR (a.status = 'EXPIRED' AND r.status = 'SENT' AND t.last_final IS DISTINCT FROM TRUE
                            AND a.updated_at >= :lateSince)
                        OR (a.status = 'AUTHORIZED' AND EXISTS (
                            SELECT 1 FROM payments.payment_intent i
                             WHERE i.card_authorization_id = a.id AND i.status = 'PENDING'
                               AND (CAST(:polling AS boolean) OR t.requested_at IS NOT NULL
                                    OR i.expires_at <= :captureOverdueBefore)))
                        OR (a.status = 'AUTHORIZED' AND EXISTS (
                            SELECT 1 FROM payments.provider_request c
                             WHERE c.card_authorization_id = a.id AND c.operation = 'CANCEL_TERMINAL_AUTHORIZATION'
                               AND (t.requested_at IS NOT NULL
                                    OR (c.status IN ('PENDING', 'SENT')
                                        AND (CAST(:polling AS boolean) OR c.created_at <= :releaseOverdueBefore))))))
                 ORDER BY t.next_check_at, t.authorization_id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("polling", polling)
            .param("lateSince", lateSince.atOffset(ZoneOffset.UTC))
            .param("captureOverdueBefore", (now - properties.smartPos.expiryGrace).atOffset(ZoneOffset.UTC))
            .param(
                "releaseOverdueBefore",
                (now - properties.smartPos.intentValidity - properties.smartPos.expiryGrace).atOffset(ZoneOffset.UTC),
            ).param("limit", limit)
            .query(UUID::class.java)
            .list()
            .map { CardAuthorizationId(checkNotNull(it)) }

    override fun markRequested(
        provider: PaymentProviderCode,
        orderId: String,
        now: Instant,
    ): List<CardAuthorizationId> =
        jdbc
            .sql(
                """
                UPDATE payments.terminal_authorization t
                   SET requested_at = :now, next_check_at = :now
                  FROM payments.card_authorization a, payments.provider_request r
                 WHERE a.id = t.authorization_id
                   AND r.card_authorization_id = t.authorization_id AND r.operation = 'START_TERMINAL_AUTHORIZATION'
                   AND r.provider = :provider
                   AND r.remote_ref = :orderId
                   AND t.held_reason IS NULL
                   AND (a.status = 'PENDING' OR (a.status = 'EXPIRED' AND a.updated_at >= :expiredSince)
                        OR (a.status = 'AUTHORIZED' AND EXISTS (
                            SELECT 1 FROM payments.payment_intent i
                             WHERE i.card_authorization_id = a.id AND i.status = 'PENDING'))
                        OR (a.status = 'AUTHORIZED' AND EXISTS (
                            SELECT 1 FROM payments.provider_request c
                             WHERE c.card_authorization_id = a.id AND c.operation = 'CANCEL_TERMINAL_AUTHORIZATION')))
                RETURNING t.authorization_id
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("provider", provider.value)
            .param("orderId", orderId)
            .param("expiredSince", (now - properties.smartPos.lateNoticeWindow).atOffset(ZoneOffset.UTC))
            .query(UUID::class.java)
            .list()
            .map { CardAuthorizationId(checkNotNull(it)) }
}
