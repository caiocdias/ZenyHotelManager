package com.zeny.hotel.billing.infrastructure

import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.application.ReceiptRequestStore
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Os pedidos de recebimento por SQL (E15 do M7): `billing.receipt_request` é mutável só na situação, na confirmação,
 * no pagamento e na versão (um trigger recusa o resto e as transições fora da D1); nunca é apagada.
 */
@Component
class JdbcReceiptRequests(
    private val jdbc: JdbcClient,
) : ReceiptRequestStore {
    override fun add(request: ReceiptRequest) {
        jdbc
            .sql(
                """
                INSERT INTO billing.receipt_request (id, folio_id, method, payment_intent_id, amount, deposit,
                    requested_shift_id, requested_by, requested_at, status, confirmed_at, payment_id, version)
                VALUES (:id, :folioId, :method, :intentId, :amount, :deposit, :shiftId, :requestedBy, :requestedAt,
                    :status, :confirmedAt, :paymentId, :version)
                """.trimIndent(),
            ).param("id", request.id.value)
            .param("folioId", request.folioId.value)
            .param("method", request.method.name)
            .param("intentId", request.paymentIntentId)
            .param("amount", request.amount.amount)
            .param("deposit", request.deposit)
            .param("shiftId", request.requestedShiftId.value)
            .param("requestedBy", request.requestedBy.value)
            .param("requestedAt", request.requestedAt.atOffset(ZoneOffset.UTC))
            .param("status", request.status.name)
            .param("confirmedAt", request.confirmedAt?.atOffset(ZoneOffset.UTC))
            .param("paymentId", request.paymentId?.value)
            .param("version", request.version)
            .update()
    }

    override fun find(id: ReceiptRequestId): ReceiptRequest? = one("WHERE id = :id", id.value)

    override fun forUpdate(id: ReceiptRequestId): ReceiptRequest? = one("WHERE id = :id FOR UPDATE", id.value)

    override fun forUpdateByIntent(intentId: UUID): ReceiptRequest? =
        one("WHERE payment_intent_id = :id FOR UPDATE", intentId)

    override fun findByIntent(intentId: UUID): ReceiptRequest? = one("WHERE payment_intent_id = :id", intentId)

    override fun page(
        folioId: FolioId,
        status: ReceiptRequestStatus?,
        afterId: UUID?,
        limit: Int,
    ): List<ReceiptRequest> =
        jdbc
            .sql(
                """
                SELECT * FROM billing.receipt_request
                WHERE folio_id = :folioId
                  AND (CAST(:status AS text) IS NULL OR status = CAST(:status AS text))
                  AND (CAST(:afterId AS uuid) IS NULL OR id > CAST(:afterId AS uuid))
                ORDER BY id
                LIMIT :limit
                """.trimIndent(),
            ).param("folioId", folioId.value)
            .param("status", status?.name)
            .param("afterId", afterId)
            .param("limit", limit)
            .query { rs, _ -> rs.request() }
            .list()

    override fun awaitingPayment(
        afterId: UUID?,
        limit: Int,
    ): List<ReceiptRequest> =
        jdbc
            .sql(
                """
                SELECT * FROM billing.receipt_request
                WHERE status = 'AWAITING_PAYMENT'
                  AND (CAST(:afterId AS uuid) IS NULL OR id > CAST(:afterId AS uuid))
                ORDER BY id
                LIMIT :limit
                """.trimIndent(),
            ).param("afterId", afterId)
            .param("limit", limit)
            .query { rs, _ -> rs.request() }
            .list()

    override fun save(request: ReceiptRequest) {
        val updated =
            jdbc
                .sql(
                    """
                    UPDATE billing.receipt_request
                    SET status = :status, confirmed_at = :confirmedAt, payment_id = :paymentId, version = version + 1
                    WHERE id = :id AND version = :version
                    """.trimIndent(),
                ).param("id", request.id.value)
                .param("status", request.status.name)
                .param("confirmedAt", request.confirmedAt?.atOffset(ZoneOffset.UTC))
                .param("paymentId", request.paymentId?.value)
                .param("version", request.version)
                .update()
        check(updated == 1) { "Pedido de recebimento ${request.id} gravado fora da trava (versão inesperada)" }
    }

    private fun one(
        where: String,
        id: UUID,
    ): ReceiptRequest? =
        jdbc
            .sql("SELECT * FROM billing.receipt_request $where")
            .param("id", id)
            .query { rs, _ -> rs.request() }
            .optional()
            .orElse(null)

    private fun ResultSet.request(): ReceiptRequest =
        ReceiptRequest.restore(
            ReceiptRequestId(getObject("id", UUID::class.java)),
            FolioId(getObject("folio_id", UUID::class.java)),
            PaymentMethod.valueOf(getString("method")),
            getObject("payment_intent_id", UUID::class.java),
            Money.of(getBigDecimal("amount")),
            getBoolean("deposit"),
            CashierShiftId(getObject("requested_shift_id", UUID::class.java)),
            UserId(getObject("requested_by", UUID::class.java)),
            getObject("requested_at", OffsetDateTime::class.java).toInstant(),
            ReceiptRequestStatus.valueOf(getString("status")),
            getObject("confirmed_at", OffsetDateTime::class.java)?.toInstant(),
            getObject("payment_id", UUID::class.java)?.let(::PaymentId),
            getLong("version"),
        )
}
