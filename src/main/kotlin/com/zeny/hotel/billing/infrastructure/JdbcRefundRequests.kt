package com.zeny.hotel.billing.infrastructure

import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.application.RefundRequestStore
import com.zeny.hotel.billing.domain.PostingApproval
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Os pedidos de reembolso por SQL (E17 do M7): `billing.refund_request` é mutável só na situação, na resolução, no
 * código da recusa, na linha de reembolso e na versão (um trigger recusa o resto e as transições fora da D1); nunca é
 * apagada.
 */
@Component
class JdbcRefundRequests(
    private val jdbc: JdbcClient,
) : RefundRequestStore {
    override fun add(request: RefundRequest) {
        jdbc
            .sql(
                """
                INSERT INTO billing.refund_request (id, folio_id, payment_id, method, deposit, amount, reason,
                    refund_id, requested_shift_id, requested_by, requested_at, approval_id, approved_by, status,
                    settled_at, failure_code, refund_payment_id, version)
                VALUES (:id, :folioId, :paymentId, :method, :deposit, :amount, :reason, :refundId, :shiftId,
                    :requestedBy, :requestedAt, :approvalId, :approvedBy, :status, :settledAt, :failureCode,
                    :refundPaymentId, :version)
                """.trimIndent(),
            ).param("id", request.id.value)
            .param("folioId", request.folioId.value)
            .param("paymentId", request.paymentId.value)
            .param("method", request.method.name)
            .param("deposit", request.deposit)
            .param("amount", request.amount.amount)
            .param("reason", request.reason)
            .param("refundId", request.refundId)
            .param("shiftId", request.requestedShiftId.value)
            .param("requestedBy", request.requestedBy.value)
            .param("requestedAt", request.requestedAt.atOffset(ZoneOffset.UTC))
            .param("approvalId", request.approval?.approvalId)
            .param("approvedBy", request.approval?.approvedBy?.value)
            .param("status", request.status.name)
            .param("settledAt", request.settledAt?.atOffset(ZoneOffset.UTC))
            .param("failureCode", request.failureCode)
            .param("refundPaymentId", request.refundPaymentId?.value)
            .param("version", request.version)
            .update()
    }

    override fun find(id: RefundRequestId): RefundRequest? = one("WHERE id = :id", id.value)

    override fun forUpdate(id: RefundRequestId): RefundRequest? = one("WHERE id = :id FOR UPDATE", id.value)

    override fun forUpdateByRefund(refundId: UUID): RefundRequest? = one("WHERE refund_id = :id FOR UPDATE", refundId)

    override fun pendingAmountOf(
        paymentId: PaymentId,
        excluding: RefundRequestId?,
    ): Money =
        Money.of(
            jdbc
                .sql(
                    """
                    SELECT COALESCE(SUM(amount), 0) FROM billing.refund_request
                    WHERE payment_id = :paymentId AND status IN ('AWAITING_REFUND', 'UNALLOCATED')
                      AND (CAST(:excluding AS uuid) IS NULL OR id <> CAST(:excluding AS uuid))
                    """.trimIndent(),
                ).param("paymentId", paymentId.value)
                .param("excluding", excluding?.value)
                .query(BigDecimal::class.java)
                .single(),
        )

    override fun manualRefundedSince(
        paymentId: PaymentId,
        since: Instant,
    ): Money =
        Money.of(
            jdbc
                .sql(
                    """
                    SELECT COALESCE(SUM(p.amount), 0) FROM billing.payment p
                    WHERE p.refund_of_id = :paymentId AND p.received_at >= :since
                      AND NOT EXISTS (SELECT 1 FROM billing.refund_request r WHERE r.refund_payment_id = p.id)
                    """.trimIndent(),
                ).param("paymentId", paymentId.value)
                .param("since", OffsetDateTime.ofInstant(since, ZoneOffset.UTC))
                .query(BigDecimal::class.java)
                .single(),
        )

    override fun page(
        folioId: FolioId,
        status: RefundRequestState?,
        afterId: UUID?,
        limit: Int,
    ): List<RefundRequest> =
        jdbc
            .sql(
                """
                SELECT * FROM billing.refund_request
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

    override fun save(request: RefundRequest) {
        val updated =
            jdbc
                .sql(
                    """
                    UPDATE billing.refund_request
                    SET status = :status, settled_at = :settledAt, failure_code = :failureCode,
                        refund_payment_id = :refundPaymentId, version = version + 1
                    WHERE id = :id AND version = :version
                    """.trimIndent(),
                ).param("id", request.id.value)
                .param("status", request.status.name)
                .param("settledAt", request.settledAt?.atOffset(ZoneOffset.UTC))
                .param("failureCode", request.failureCode)
                .param("refundPaymentId", request.refundPaymentId?.value)
                .param("version", request.version)
                .update()
        check(updated == 1) { "Pedido de reembolso ${request.id} gravado fora da trava (versão inesperada)" }
    }

    private fun one(
        where: String,
        id: UUID,
    ): RefundRequest? =
        jdbc
            .sql("SELECT * FROM billing.refund_request $where")
            .param("id", id)
            .query { rs, _ -> rs.request() }
            .optional()
            .orElse(null)

    private fun ResultSet.request(): RefundRequest =
        RefundRequest.restore(
            RefundRequestId(getObject("id", UUID::class.java)),
            FolioId(getObject("folio_id", UUID::class.java)),
            PaymentId(getObject("payment_id", UUID::class.java)),
            PaymentMethod.valueOf(getString("method")),
            getBoolean("deposit"),
            Money.of(getBigDecimal("amount")),
            getString("reason"),
            getObject("refund_id", UUID::class.java),
            CashierShiftId(getObject("requested_shift_id", UUID::class.java)),
            UserId(getObject("requested_by", UUID::class.java)),
            getObject("requested_at", OffsetDateTime::class.java).toInstant(),
            getObject("approval_id", UUID::class.java)?.let {
                PostingApproval(it, UserId(getObject("approved_by", UUID::class.java)))
            },
            RefundRequestState.valueOf(getString("status")),
            getObject("settled_at", OffsetDateTime::class.java)?.toInstant(),
            getString("failure_code"),
            getObject("refund_payment_id", UUID::class.java)?.let(::PaymentId),
            getLong("version"),
        )
}
