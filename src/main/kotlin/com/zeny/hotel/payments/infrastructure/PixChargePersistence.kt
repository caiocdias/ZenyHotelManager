// O nome do arquivo segue o plano (as duas tabelas da cobrança Pix); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.application.PixCharge
import com.zeny.hotel.payments.application.PixChargeCheck
import com.zeny.hotel.payments.application.PixChargeRecord
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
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
    override fun find(intentId: PaymentIntentId): PixChargeRecord? =
        jdbc
            .sql(
                """
                SELECT r.id, r.idempotency_reference, r.status, c.copy_and_paste
                  FROM payments.provider_request r
                  LEFT JOIN payments.pix_charge c ON c.intent_id = r.payment_intent_id
                 WHERE r.payment_intent_id = :intent AND r.operation = 'CREATE_PIX_CHARGE'
                """.trimIndent(),
            ).param("intent", intentId.value)
            .query { rs, _ ->
                PixChargeRecord(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    rs.getString("idempotency_reference"),
                    ProviderRequestStatus.valueOf(rs.getString("status")),
                    rs.getString("copy_and_paste"),
                )
            }.optional()
            .orElse(null)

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
}
