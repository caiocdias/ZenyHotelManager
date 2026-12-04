// O nome do arquivo segue o plano (a cadência da devolução); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.RefundCheck
import com.zeny.hotel.payments.application.RefundCheckStore
import com.zeny.hotel.payments.application.RefundRecord
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A cadência das devoluções por SQL, na transação corrente (D4 da E16 do M7). */
@Component
class JdbcRefundCheckStore(
    private val jdbc: JdbcClient,
) : RefundCheckStore {
    override fun add(check: RefundCheck) {
        jdbc
            .sql(
                "INSERT INTO payments.refund_check (refund_id, next_check_at, checks) " +
                    "VALUES (:refund, :nextCheckAt, :checks)",
            ).param("refund", check.refundId)
            .param("nextCheckAt", check.nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("checks", check.checks)
            .update()
    }

    override fun findAll(refundIds: Collection<UUID>): Map<UUID, RefundRecord> {
        if (refundIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT f.id, f.intent_id, f.amount, f.status, f.failure_code, f.requested_at,
                       COALESCE(f.succeeded_at, f.failed_at) AS settled_at, c.next_check_at, c.checks,
                       r.id AS request_id, r.status AS request_status, r.in_flight, r.claimed_environment,
                       r.remote_ref
                  FROM payments.refund f
                  JOIN payments.refund_check c ON c.refund_id = f.id
                  JOIN payments.provider_request r ON r.refund_id = f.id AND r.operation = 'REFUND'
                 WHERE f.id IN (:refunds)
                """.trimIndent(),
            ).param("refunds", refundIds)
            .query { rs, _ ->
                RefundRecord(
                    refundId = checkNotNull(rs.getObject("id", UUID::class.java)),
                    intentId = PaymentIntentId(checkNotNull(rs.getObject("intent_id", UUID::class.java))),
                    amount = Money.of(rs.getBigDecimal("amount")),
                    status = PaymentRefundStatus.valueOf(rs.getString("status")),
                    failureCode = rs.getString("failure_code"),
                    requestedAt = instant(rs.getObject("requested_at", OffsetDateTime::class.java)),
                    settledAt = rs.getObject("settled_at", OffsetDateTime::class.java)?.toInstant(),
                    nextCheckAt = instant(rs.getObject("next_check_at", OffsetDateTime::class.java)),
                    checks = rs.getInt("checks"),
                    requestId = checkNotNull(rs.getObject("request_id", UUID::class.java)),
                    requestStatus = ProviderRequestStatus.valueOf(rs.getString("request_status")),
                    requestInFlight = rs.getBoolean("in_flight"),
                    requestEnvironment = rs.getString("claimed_environment")?.let(PaymentProviderEnvironment::valueOf),
                    requestRemoteRef = rs.getString("remote_ref"),
                )
            }.list()
            .associateBy { it.refundId }
    }

    override fun due(
        now: Instant,
        limit: Int,
    ): List<UUID> =
        jdbc
            .sql(
                """
                SELECT c.refund_id
                  FROM payments.refund_check c
                  JOIN payments.refund f ON f.id = c.refund_id
                 WHERE f.status = 'REQUESTED' AND c.next_check_at <= :now
                 ORDER BY c.next_check_at, c.refund_id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("limit", limit)
            .query(UUID::class.java)
            .list()
            .map { checkNotNull(it) }

    override fun record(
        refundId: UUID,
        nextCheckAt: Instant,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE payments.refund_check SET checks = checks + 1, next_check_at = :nextCheckAt " +
                    "WHERE refund_id = :refund",
            ).param("nextCheckAt", nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("refund", refundId)
            .update() == 1

    private fun instant(value: OffsetDateTime?) = checkNotNull(value).toInstant()
}
