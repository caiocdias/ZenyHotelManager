// O nome do arquivo segue o plano (a persistência da operação de terminal); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.NewTerminalOperationRow
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationRecord
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * As operações de terminal por SQL, na transação corrente (D8 da E18 do M7): `payments.terminal_operation` nasce com a
 * intenção; o apelido, o id do terminal e a criação nunca mudam (o banco recusa); a cadência, o aviso, a última
 * situação vista e o motivo de estar segura mudam por `UPDATE`.
 */
@Component
@Suppress("TooManyFunctions") // uma função por coluna mutável da cadência e da verificação
class JdbcTerminalOperationStore(
    private val jdbc: JdbcClient,
    private val properties: PaymentsProperties,
) : TerminalOperationStore {
    override fun add(row: NewTerminalOperationRow) {
        jdbc
            .sql(
                """
                INSERT INTO payments.terminal_operation
                    (intent_id, terminal_alias, terminal_ref, next_check_at, checks, created_at)
                VALUES (:intent, :alias, :ref, :nextCheckAt, 0, :createdAt)
                """.trimIndent(),
            ).param("intent", row.intentId.value)
            .param("alias", row.terminalAlias)
            .param("ref", row.terminalRef)
            .param("nextCheckAt", row.nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("createdAt", row.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun findAll(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, TerminalOperationRecord> {
        if (intentIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT t.intent_id, t.terminal_alias, t.terminal_ref, r.id, r.status, t.requested_at, t.last_state,
                       t.last_final,
                       t.held_reason, t.held_reason IS NOT NULL AND NOT EXISTS (
                           SELECT 1 FROM payments.held_intent_resolution h WHERE h.intent_id = t.intent_id
                              AND (h.action = 'CONFIRMED' OR h.reconciliation_item_id IS NULL))
                       AND NOT EXISTS (
                           SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = t.intent_id) AS held
                  FROM payments.terminal_operation t
                  JOIN payments.provider_request r
                    ON r.payment_intent_id = t.intent_id AND r.operation = 'START_TERMINAL_OPERATION'
                 WHERE t.intent_id IN (:intents)
                """.trimIndent(),
            ).param("intents", intentIds.map { it.value })
            .query { rs, _ ->
                TerminalOperationRecord(
                    PaymentIntentId(checkNotNull(rs.getObject("intent_id", UUID::class.java))),
                    rs.getString("terminal_alias"),
                    rs.getString("terminal_ref"),
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    ProviderRequestStatus.valueOf(rs.getString("status")),
                    rs.getObject("requested_at", OffsetDateTime::class.java)?.toInstant(),
                    rs.getString("last_state")?.let(TerminalOperationState::valueOf),
                    rs.getObject("last_final") as Boolean?,
                    rs.getString("held_reason")?.let(TerminalHoldReason::valueOf),
                    rs.getBoolean("held"),
                )
            }.list()
            .associateBy { it.intentId }
    }

    override fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
        lateSince: Instant,
    ): List<PaymentIntentId> =
        jdbc
            .sql(
                """
                SELECT t.intent_id
                  FROM payments.terminal_operation t
                  JOIN payments.payment_intent i ON i.id = t.intent_id
                  JOIN payments.provider_request r
                    ON r.payment_intent_id = t.intent_id AND r.operation = 'START_TERMINAL_OPERATION'
                 WHERE t.next_check_at <= :now
                   AND t.held_reason IS NULL
                   AND ((i.status = 'PENDING'
                         AND (CAST(:polling AS boolean) OR t.requested_at IS NOT NULL OR i.expires_at <= :now))
                        OR (i.status = 'EXPIRED' AND r.status = 'SENT' AND t.last_final IS DISTINCT FROM TRUE
                            AND i.expired_at >= :lateSince)
                        OR (i.status = 'SUCCEEDED' AND r.status = 'SENT' AND i.succeeded_at >= :lateSince))
                 ORDER BY t.next_check_at, t.intent_id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("polling", polling)
            .param("lateSince", lateSince.atOffset(ZoneOffset.UTC))
            .param("limit", limit)
            .query(UUID::class.java)
            .list()
            .map { PaymentIntentId(checkNotNull(it)) }

    override fun recordCheck(
        intentId: PaymentIntentId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    ) {
        jdbc
            .sql(
                """
                UPDATE payments.terminal_operation
                   SET checks = checks + 1, next_check_at = :nextCheckAt,
                       requested_at = CASE WHEN CAST(:served AS boolean) AND requested_at <= :startedAt THEN NULL
                                           ELSE requested_at END
                 WHERE intent_id = :intent
                """.trimIndent(),
            ).param("nextCheckAt", nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("served", served)
            .param("startedAt", startedAt.atOffset(ZoneOffset.UTC))
            .param("intent", intentId.value)
            .update()
    }

    override fun recordState(
        intentId: PaymentIntentId,
        state: TerminalOperationState,
        final: Boolean,
    ) {
        jdbc
            .sql(
                "UPDATE payments.terminal_operation SET last_state = :state, last_final = :final " +
                    "WHERE intent_id = :intent",
            ).param("state", state.name)
            .param("final", final)
            .param("intent", intentId.value)
            .update()
    }

    override fun hold(
        intentId: PaymentIntentId,
        reason: TerminalHoldReason,
        exhaustedRequest: UUID?,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE payments.terminal_operation SET held_reason = :reason " +
                    "WHERE intent_id = :intent AND held_reason IS NULL" +
                    (if (exhaustedRequest != null) EXHAUSTED_REQUEST_CONDITION else ""),
            ).param("reason", reason.name)
            .param("intent", intentId.value)
            .param("request", exhaustedRequest, Types.OTHER)
            .update() == 1

    override fun clearRequested(
        intentId: PaymentIntentId,
        before: Instant,
    ) {
        jdbc
            .sql(
                "UPDATE payments.terminal_operation SET requested_at = NULL " +
                    "WHERE intent_id = :intent AND requested_at <= :before",
            ).param("intent", intentId.value)
            .param("before", before.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun markRequested(
        provider: PaymentProviderCode,
        orderId: String,
        now: Instant,
    ): List<PaymentIntentId> =
        jdbc
            .sql(
                """
                UPDATE payments.terminal_operation t
                   SET requested_at = :now, next_check_at = :now
                  FROM payments.payment_intent i, payments.provider_request r
                 WHERE i.id = t.intent_id
                   AND r.payment_intent_id = t.intent_id AND r.operation = 'START_TERMINAL_OPERATION'
                   AND i.provider = :provider
                   AND r.remote_ref = :orderId
                   AND t.held_reason IS NULL
                   AND (i.status = 'PENDING'
                        OR (i.status = 'EXPIRED' AND i.expired_at >= :expiredSince)
                        OR (i.status = 'SUCCEEDED' AND i.succeeded_at >= :expiredSince))
                RETURNING t.intent_id
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("provider", provider.value)
            .param("orderId", orderId)
            .param("expiredSince", (now - properties.smartPos.lateNoticeWindow).atOffset(ZoneOffset.UTC))
            .query(UUID::class.java)
            .list()
            .map { PaymentIntentId(checkNotNull(it)) }
}

/**
 * A condição do `hold` com o pedido esgotado (E33 do M7): o pedido `:request` segue `FAILED` ou `DISMISSED` com a
 * marca de escrita em curso no momento da escrita, e não só na releitura de antes (um `retry` no meio o deixa
 * pendente, e a conciliação volta a tomá-lo).
 */
internal const val EXHAUSTED_REQUEST_CONDITION =
    " AND EXISTS (SELECT 1 FROM payments.provider_request r WHERE r.id = :request AND r.in_flight " +
        "AND r.status IN ('FAILED', 'DISMISSED'))"
