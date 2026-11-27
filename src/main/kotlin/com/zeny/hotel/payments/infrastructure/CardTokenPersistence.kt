// O nome do arquivo segue o plano (a persistência do token de cartão); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.CardTokenStore
import com.zeny.hotel.payments.application.NewCardTokenRow
import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.shared.FieldCipher
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Os tokens de cartão por SQL, na transação corrente (D1 da E20 do M7): o token do provedor e o titular são cifrados
 * pelo [FieldCipher] antes de sair do processo e nunca são gravados em claro; a leitura decifra só o titular (o token
 * do provedor não é lido de volta), e a leitura travada e a da trilha nem ele. A remoção e o expurgo apagam os dois.
 */
@Component
@Suppress("TooManyFunctions") // a porta inteira do token: a gravação, as leituras, as transições e o expurgo
class JdbcCardTokenStore(
    private val jdbc: JdbcClient,
    private val cipher: FieldCipher,
) : CardTokenStore {
    override fun add(row: NewCardTokenRow) {
        jdbc
            .sql(
                """
                INSERT INTO payments.card_token (id, owner_type, owner_id, provider, environment, token_ciphertext,
                    holder_ciphertext, brand, last4, expiry_month, expiry_year, status, created_at, created_by)
                VALUES (:id, :ownerType, :ownerId, :provider, :environment, :token, :holder, :brand, :last4, :month,
                    :year, 'ACTIVE', :createdAt, :createdBy)
                """.trimIndent(),
            ).param("id", row.id.value)
            .param("ownerType", row.token.owner.type.name)
            .param("ownerId", row.token.owner.id)
            .param("provider", row.provider.value)
            .param("environment", row.environment.name)
            .param("token", cipher.encrypt(row.token.token))
            .param("holder", cipher.encrypt(row.token.holderName))
            .param("brand", row.token.brand)
            .param("last4", row.token.last4, Types.CHAR)
            .param("month", row.token.expiryMonth)
            .param("year", row.token.expiryYear)
            .param("createdAt", row.createdAt.utc())
            .param("createdBy", row.createdBy?.value, Types.OTHER)
            .update()
    }

    override fun find(id: CardTokenId): CardToken? =
        jdbc
            .sql("$SELECT WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> rs.cardToken() }
            .optional()
            .orElse(null)

    override fun findWithoutHolder(id: CardTokenId): CardToken? =
        jdbc
            .sql("$SELECT WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> rs.cardToken(withHolder = false) }
            .optional()
            .orElse(null)

    override fun findForUpdate(id: CardTokenId): CardToken? =
        jdbc
            .sql("$SELECT WHERE id = :id FOR UPDATE")
            .param("id", id.value)
            .query { rs, _ -> rs.cardToken(withHolder = false) }
            .optional()
            .orElse(null)

    override fun activeOfOwnerForUpdate(owner: CardTokenOwner): List<CardToken> =
        jdbc
            .sql("$SELECT WHERE owner_type = :type AND owner_id = :id AND status = 'ACTIVE' ORDER BY id FOR UPDATE")
            .param("type", owner.type.name)
            .param("id", owner.id)
            .query { rs, _ -> rs.cardToken(withHolder = false) }
            .list()

    override fun setPurgeAfter(
        id: CardTokenId,
        purgeAfter: Instant?,
    ) {
        val updated =
            jdbc
                .sql("UPDATE payments.card_token SET purge_after = :purgeAfter WHERE id = :id AND status = 'ACTIVE'")
                .param("id", id.value)
                .param("purgeAfter", purgeAfter?.utc(), Types.TIMESTAMP_WITH_TIMEZONE)
                .update()
        check(updated == 1) { "O token de cartão $id não estava ativo" }
    }

    override fun ofOwner(owner: CardTokenOwner): List<CardToken> =
        jdbc
            .sql("$SELECT WHERE owner_type = :type AND owner_id = :id ORDER BY created_at DESC, id DESC")
            .param("type", owner.type.name)
            .param("id", owner.id)
            .query { rs, _ -> rs.cardToken() }
            .list()

    override fun end(
        id: CardTokenId,
        status: CardTokenStatus,
        endedAt: Instant,
        endedBy: UserId?,
    ) {
        require(status != CardTokenStatus.ACTIVE) { "Um token só termina removido ou expurgado" }
        val updated =
            jdbc
                .sql(
                    "UPDATE payments.card_token SET status = :status, token_ciphertext = NULL, " +
                        "holder_ciphertext = NULL, ended_at = :endedAt, ended_by = :endedBy " +
                        "WHERE id = :id AND status = 'ACTIVE'",
                ).param("id", id.value)
                .param("status", status.name)
                .param("endedAt", endedAt.utc())
                .param("endedBy", endedBy?.value, Types.OTHER)
                .update()
        check(updated == 1) { "O token de cartão $id não estava ativo" }
    }

    override fun dueForPurge(
        now: Instant,
        ceilingCutoff: Int,
        limit: Int,
    ): List<CardTokenId> =
        jdbc
            .sql(
                "SELECT id FROM payments.card_token WHERE status = 'ACTIVE' " +
                    "AND ((expiry_year * 12 + expiry_month) < :cutoff OR purge_after <= :now) " +
                    "ORDER BY (expiry_year * 12 + expiry_month), purge_after, created_at, id LIMIT :limit",
            ).param("cutoff", ceilingCutoff)
            .param("now", now.utc())
            .param("limit", limit)
            .query { rs, _ -> CardTokenId(checkNotNull(rs.getObject("id", UUID::class.java))) }
            .list()

    /** O token da linha; o titular só é decifrado com [withHolder] e no `ACTIVE`. */
    private fun ResultSet.cardToken(withHolder: Boolean = true): CardToken {
        val status = CardTokenStatus.valueOf(getString("status"))
        return CardToken(
            CardTokenId(checkNotNull(getObject("id", UUID::class.java))),
            CardTokenOwner(
                CardTokenOwnerType.valueOf(getString("owner_type")),
                checkNotNull(getObject("owner_id", UUID::class.java)),
            ),
            PaymentProviderCode(getString("provider")),
            PaymentProviderEnvironment.valueOf(getString("environment")),
            getString("brand"),
            getString("last4"),
            getString("holder_ciphertext")
                ?.takeIf { withHolder && status == CardTokenStatus.ACTIVE }
                ?.let(cipher::decrypt),
            getInt("expiry_month"),
            getInt("expiry_year"),
            status,
            instant("purge_after"),
            checkNotNull(instant("created_at")),
            getObject("created_by", UUID::class.java)?.let(::UserId),
            instant("ended_at"),
            getObject("ended_by", UUID::class.java)?.let(::UserId),
        )
    }

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    private companion object {
        const val SELECT =
            "SELECT id, owner_type, owner_id, provider, environment, holder_ciphertext, brand, last4, expiry_month, " +
                "expiry_year, status, purge_after, created_at, created_by, ended_at, ended_by FROM payments.card_token"
    }
}
