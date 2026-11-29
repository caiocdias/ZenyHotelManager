package com.zeny.hotel.guests.infrastructure

import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeStore
import com.zeny.hotel.guests.application.GuestsDirectory
import com.zeny.hotel.guests.application.PurgeHolder
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * O expurgo dos dados sensíveis por `JdbcClient` (M8 E16): trava com `SELECT … FOR UPDATE` e grava com `UPDATE`, sem
 * carregar a entidade `Guest`, cujo conversor decifraria as colunas (um valor com chave já retirada do anel não
 * decifra, e o expurgo existe justamente para apagá-lo). A trava segue a da anonimização: o titular primeiro, depois a
 * cadeia dos absorvidos, em ordem de id.
 */
@Component
class JdbcGuestSensitiveDataPurgeStore(
    private val jdbc: JdbcClient,
    private val directory: GuestsDirectory,
) : GuestSensitiveDataPurgeStore {
    override fun holders(): List<GuestId> =
        jdbc
            .sql(
                """
                WITH RECURSIVE up(id, merged_into) AS (
                    SELECT g.id, g.merged_into FROM guests.guest g
                    WHERE g.sensitive_data IS NOT NULL OR g.gender_description IS NOT NULL
                    UNION
                    SELECT p.id, p.merged_into FROM guests.guest p JOIN up ON p.id = up.merged_into
                )
                SELECT r.id FROM guests.guest r
                WHERE r.status = 'ACTIVE' AND r.id IN (SELECT id FROM up)
                ORDER BY r.id
                """.trimIndent(),
            ).query { rs, _ -> GuestId(rs.getObject("id", UUID::class.java)) }
            .list()

    override fun holder(
        holder: GuestId,
        forUpdate: Boolean,
    ): PurgeHolder? {
        val lock = if (forUpdate) " FOR UPDATE" else ""
        val active =
            jdbc
                .sql("SELECT status FROM guests.guest WHERE id = :id$lock")
                .param("id", holder.value)
                .query(String::class.java)
                .optional()
                .orElse(null) == ACTIVE
        if (!active) return null
        val guestIds = listOf(holder) + directory.absorbedChain(holder)
        val references =
            jdbc
                .sql(
                    "SELECT COALESCE(sensitive_data_recorded_at, created_at) AS reference FROM guests.guest " +
                        "WHERE id IN (:ids) AND (sensitive_data IS NOT NULL OR gender_description IS NOT NULL) " +
                        "ORDER BY id$lock",
                ).param("ids", guestIds.map { it.value })
                .query { rs, _ -> rs.getObject("reference", OffsetDateTime::class.java).toInstant() }
                .list()
        return PurgeHolder(guestIds, references.maxOrNull())
    }

    override fun purge(
        guestIds: List<GuestId>,
        now: Instant,
    ): Int =
        jdbc
            .sql(
                """
                UPDATE guests.guest
                SET sensitive_data = NULL, gender_description = NULL, sensitive_data_recorded_at = NULL,
                    version = version + 1, updated_at = :now
                WHERE id IN (:ids)
                  AND (sensitive_data IS NOT NULL OR gender_description IS NOT NULL
                       OR sensitive_data_recorded_at IS NOT NULL)
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("ids", guestIds.map { it.value })
            .update()

    private companion object {
        const val ACTIVE = "ACTIVE"
    }
}
