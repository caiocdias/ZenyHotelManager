// O nome do arquivo segue o plano (a persistência do estorno TEF); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.TefRefundStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** O prazo do reporte do estorno TEF por SQL, na transação corrente (E25 do M7). */
@Component
class JdbcTefRefundStore(
    private val jdbc: JdbcClient,
) : TefRefundStore {
    override fun add(
        refundId: UUID,
        expiresAt: Instant,
        now: Instant,
    ) {
        jdbc
            .sql(
                "INSERT INTO payments.tef_refund (refund_id, expires_at, created_at) " +
                    "VALUES (:refund, :expiresAt, :createdAt)",
            ).param("refund", refundId)
            .param("expiresAt", expiresAt.utc())
            .param("createdAt", now.utc())
            .update()
    }

    override fun expiresAtAll(refundIds: Collection<UUID>): Map<UUID, Instant> {
        if (refundIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT refund_id, expires_at FROM payments.tef_refund WHERE refund_id IN (:refunds)")
            .param("refunds", refundIds)
            .query { rs, _ ->
                checkNotNull(rs.getObject("refund_id", UUID::class.java)) to
                    checkNotNull(rs.getObject("expires_at", OffsetDateTime::class.java)).toInstant()
            }.list()
            .toMap()
    }

    override fun overdue(
        now: Instant,
        limit: Int,
    ): List<UUID> =
        jdbc
            .sql(
                """
                SELECT t.refund_id
                  FROM payments.tef_refund t
                  JOIN payments.refund f ON f.id = t.refund_id
                 WHERE f.status = 'REQUESTED' AND t.expires_at <= :now
                 ORDER BY t.expires_at, t.refund_id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.utc())
            .param("limit", limit)
            .query(UUID::class.java)
            .list()
            .map { checkNotNull(it) }

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    override fun approvedAfterFailure(intentId: UUID): Boolean =
        jdbc
            .sql(
                """
                SELECT EXISTS (
                    SELECT 1
                      FROM payments.tef_refund_report r
                      JOIN payments.refund f ON f.id = r.refund_id
                     WHERE f.intent_id = :intent AND f.status = 'FAILED' AND r.result = 'APPROVED')
                """.trimIndent(),
            ).param("intent", intentId)
            .query(Boolean::class.java)
            .single()
}
