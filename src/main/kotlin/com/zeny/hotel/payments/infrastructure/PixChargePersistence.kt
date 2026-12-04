// O nome do arquivo segue o plano (as duas tabelas da cobrança Pix); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PixCharge
import com.zeny.hotel.payments.application.PixChargeCheck
import com.zeny.hotel.payments.application.PixChargeRecord
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * As cobranças Pix por SQL, na transação corrente (D2 e D6 da E02 do M7): `payments.pix_charge` só recebe `INSERT`
 * (*append-only*); `payments.pix_charge_check` é gravada por `INSERT … ON CONFLICT DO UPDATE`.
 */
@Component
class JdbcPixChargeStore(
    private val jdbc: JdbcClient,
) : PixChargeStore {
    override fun findAll(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, PixChargeRecord> {
        if (intentIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT r.payment_intent_id, r.id, r.idempotency_reference, r.status, r.in_flight, r.claimed_environment, c.copy_and_paste,
                       s.environment AS provider_environment
                  FROM payments.provider_request r
                  LEFT JOIN payments.pix_charge c ON c.intent_id = r.payment_intent_id
                  LEFT JOIN payments.provider_settings s ON s.code = r.provider
                 WHERE r.payment_intent_id IN (:intents) AND r.operation = 'CREATE_PIX_CHARGE'
                """.trimIndent(),
            ).param("intents", intentIds.map { it.value })
            .query { rs, _ ->
                PaymentIntentId(checkNotNull(rs.getObject("payment_intent_id", UUID::class.java))) to
                    PixChargeRecord(
                        checkNotNull(rs.getObject("id", UUID::class.java)),
                        rs.getString("idempotency_reference"),
                        ProviderRequestStatus.valueOf(rs.getString("status")),
                        rs.getString("copy_and_paste"),
                        rs.getBoolean("in_flight"),
                        rs.getString("claimed_environment")?.let(PaymentProviderEnvironment::valueOf),
                        rs.getString("provider_environment")?.let(PaymentProviderEnvironment::valueOf),
                    )
            }.list()
            .toMap()
    }

    override fun add(charge: PixCharge) {
        jdbc
            .sql(
                "INSERT INTO payments.pix_charge (intent_id, copy_and_paste, created_at) " +
                    "VALUES (:intent, :copyAndPaste, :createdAt)",
            ).param("intent", charge.intentId.value)
            .param("copyAndPaste", charge.copyAndPaste)
            .param("createdAt", charge.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun heldOf(intentIds: Collection<PaymentIntentId>): Set<PaymentIntentId> {
        if (intentIds.isEmpty()) return emptySet()
        return jdbc
            .sql(
                "SELECT DISTINCT d.intent_id FROM payments.confirmation_discrepancy d " +
                    "WHERE d.intent_id IN (:intents) AND d.kind IN (:kinds) " +
                    // A resolução da E29 (D3): a confirmada e a encerrada sem dinheiro sem dono não seguram mais; a
                    // encerrada com a transação de valor diferente segue `held` (o dinheiro pode ter saído).
                    "AND NOT EXISTS (SELECT 1 FROM payments.held_intent_resolution r WHERE r.intent_id = d.intent_id " +
                    "AND (r.action = 'CONFIRMED' OR r.reconciliation_item_id IS NULL)) " +
                    // A resolução da intenção já final (E40) também a libera.
                    "AND NOT EXISTS (SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = d.intent_id)",
            ).param("intents", intentIds.map { it.value })
            .param("kinds", ConfirmationDiscrepancyKind.HOLDING_PENDING.map { it.name })
            .query { rs, _ -> PaymentIntentId(checkNotNull(rs.getObject(1, UUID::class.java))) }
            .list()
            .toSet()
    }

    override fun checkOf(intentId: PaymentIntentId): PixChargeCheck? =
        jdbc
            .sql(
                "SELECT next_check_at, checks, requested_at FROM payments.pix_charge_check WHERE intent_id = :intent",
            ).param("intent", intentId.value)
            .query { rs, _ ->
                PixChargeCheck(
                    intentId,
                    checkNotNull(rs.getObject("next_check_at", OffsetDateTime::class.java)).toInstant(),
                    rs.getInt("checks"),
                    rs.getObject("requested_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.optional()
            .orElse(null)

    override fun saveCheck(check: PixChargeCheck) {
        jdbc
            .sql(
                """
                INSERT INTO payments.pix_charge_check (intent_id, next_check_at, checks, requested_at)
                VALUES (:intent, :nextCheckAt, :checks, :requestedAt)
                ON CONFLICT (intent_id) DO UPDATE
                   SET next_check_at = EXCLUDED.next_check_at, checks = EXCLUDED.checks,
                       requested_at = EXCLUDED.requested_at
                """.trimIndent(),
            ).param("intent", check.intentId.value)
            .param("nextCheckAt", check.nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("checks", check.checks)
            .param("requestedAt", check.requestedAt?.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun markRequested(
        provider: PaymentProviderCode,
        txids: Set<String>,
        now: Instant,
        expiredSince: Instant,
    ): List<PaymentIntentId> {
        if (txids.isEmpty()) return emptyList()
        return jdbc
            .sql(
                """
                UPDATE payments.pix_charge_check c
                   SET requested_at = :now, next_check_at = :now
                  FROM payments.payment_intent i
                 WHERE c.intent_id = i.id
                   AND i.provider = :provider
                   AND i.provider_reference IN (:txids)
                   AND ((i.status = 'PENDING'
                         AND NOT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy h
                                          WHERE h.intent_id = i.id
                                            AND h.kind IN ('AMOUNT_MISMATCH', 'DUPLICATE_END_TO_END_ID')))
                        OR (i.status = 'EXPIRED' AND i.expired_at >= :expiredSince
                            AND NOT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy d
                                             WHERE d.intent_id = i.id AND d.kind = 'PAID_AFTER_EXPIRY')))
                RETURNING c.intent_id
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("provider", provider.value)
            .param("txids", txids)
            .param("expiredSince", expiredSince.atOffset(ZoneOffset.UTC))
            .query(UUID::class.java)
            .list()
            .map { PaymentIntentId(checkNotNull(it)) }
    }

    override fun recordCheck(
        intentId: PaymentIntentId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    ) {
        jdbc
            .sql(
                """
                UPDATE payments.pix_charge_check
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

    override fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
    ): List<PaymentIntentId> =
        jdbc
            .sql(
                """
                SELECT c.intent_id
                  FROM payments.pix_charge_check c
                  JOIN payments.payment_intent i ON i.id = c.intent_id
                 WHERE c.next_check_at <= :now
                   AND ((i.status = 'PENDING'
                         AND (CAST(:polling AS boolean) OR c.requested_at IS NOT NULL OR i.expires_at <= :now)
                         AND NOT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy h
                                          WHERE h.intent_id = i.id
                                            AND h.kind IN ('AMOUNT_MISMATCH', 'DUPLICATE_END_TO_END_ID')))
                        OR (i.status = 'EXPIRED' AND c.requested_at IS NOT NULL))
                 ORDER BY c.next_check_at, c.intent_id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("polling", polling)
            .param("limit", limit)
            .query(UUID::class.java)
            .list()
            .map { PaymentIntentId(checkNotNull(it)) }

    override fun clearRequested(
        intentId: PaymentIntentId,
        before: Instant,
    ) {
        jdbc
            .sql(
                "UPDATE payments.pix_charge_check SET requested_at = NULL " +
                    "WHERE intent_id = :intent AND requested_at <= :before",
            ).param("intent", intentId.value)
            .param("before", before.atOffset(ZoneOffset.UTC))
            .update()
    }
}
