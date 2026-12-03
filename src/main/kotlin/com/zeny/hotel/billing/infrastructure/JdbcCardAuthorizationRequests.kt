package com.zeny.hotel.billing.infrastructure

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.application.CardAuthorizationRequestStore
import com.zeny.hotel.billing.domain.CardAuthorizationRequest
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Os pedidos de caução integrada por SQL (E04 do M7): `billing.card_authorization_request` é só `INSERT` e `SELECT`
 * (o papel da aplicação não tem `UPDATE` nem `DELETE`, e um gatilho recusa os dois ao dono também).
 */
@Component
class JdbcCardAuthorizationRequests(
    private val jdbc: JdbcClient,
) : CardAuthorizationRequestStore {
    override fun add(request: CardAuthorizationRequest) {
        jdbc
            .sql(
                """
                INSERT INTO billing.card_authorization_request (id, folio_id, card_authorization_id, amount,
                    requested_by, requested_at)
                VALUES (:id, :folioId, :authorizationId, :amount, :requestedBy, :requestedAt)
                """.trimIndent(),
            ).param("id", request.id.value)
            .param("folioId", request.folioId.value)
            .param("authorizationId", request.cardAuthorizationId)
            .param("amount", request.amount.amount)
            .param("requestedBy", request.requestedBy.value)
            .param("requestedAt", request.requestedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun find(id: CardAuthorizationRequestId): CardAuthorizationRequest? =
        jdbc
            .sql("SELECT * FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> rs.request() }
            .optional()
            .orElse(null)

    override fun ofAuthorizations(authorizationIds: Collection<UUID>): List<CardAuthorizationRequest> =
        if (authorizationIds.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql("SELECT * FROM billing.card_authorization_request WHERE card_authorization_id IN (:ids)")
                .param("ids", authorizationIds)
                .query { rs, _ -> rs.request() }
                .list()
        }

    override fun allOf(folioId: FolioId): List<CardAuthorizationRequest> =
        jdbc
            .sql("SELECT * FROM billing.card_authorization_request WHERE folio_id = :folioId ORDER BY id")
            .param("folioId", folioId.value)
            .query { rs, _ -> rs.request() }
            .list()

    override fun page(
        folioId: FolioId,
        afterId: UUID?,
        limit: Int,
    ): List<CardAuthorizationRequest> =
        jdbc
            .sql(
                """
                SELECT * FROM billing.card_authorization_request
                WHERE folio_id = :folioId AND (CAST(:afterId AS uuid) IS NULL OR id > CAST(:afterId AS uuid))
                ORDER BY id
                LIMIT :limit
                """.trimIndent(),
            ).param("folioId", folioId.value)
            .param("afterId", afterId)
            .param("limit", limit)
            .query { rs, _ -> rs.request() }
            .list()

    private fun ResultSet.request(): CardAuthorizationRequest =
        CardAuthorizationRequest.restore(
            CardAuthorizationRequestId(getObject("id", UUID::class.java)),
            FolioId(getObject("folio_id", UUID::class.java)),
            getObject("card_authorization_id", UUID::class.java),
            Money.of(getBigDecimal("amount")),
            UserId(getObject("requested_by", UUID::class.java)),
            getObject("requested_at", OffsetDateTime::class.java).toInstant(),
        )
}
