package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.application.CardAuthorizationReportStore
import com.zeny.hotel.payments.application.CardAuthorizationStore
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.CardAuthorizationReport
import com.zeny.hotel.payments.domain.CardAuthorizationReportKind
import com.zeny.hotel.payments.domain.CardAuthorizationReportSource
import com.zeny.hotel.shared.Money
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
 * As pré-autorizações de cartão por SQL, na transação corrente (E19 do M7): a mudança vem sempre com a linha travada
 * (`FOR UPDATE`), então a versão sobe sem conferir a anterior.
 */
@Component
class JdbcCardAuthorizationStore(
    private val jdbc: JdbcClient,
) : CardAuthorizationStore {
    override fun add(authorization: CardAuthorization) {
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, created_by, updated_at, version)
                VALUES (:id, :purpose, :targetType, :targetId, :amount, :mode, :status, :reportExpiresAt, :createdAt,
                    :createdBy, :updatedAt, :version)
                """.trimIndent(),
            ).param("id", authorization.id.value)
            .param("purpose", authorization.purpose.value)
            .param("targetType", authorization.target.type)
            .param("targetId", authorization.target.id)
            .param("amount", authorization.amount.amount)
            .param("mode", authorization.mode.name)
            .param("status", authorization.status.name)
            .param("reportExpiresAt", authorization.reportExpiresAt.utc())
            .param("createdAt", authorization.createdAt.utc())
            .param("createdBy", authorization.createdBy?.value, Types.OTHER)
            .param("updatedAt", authorization.updatedAt.utc())
            .param("version", authorization.version)
            .update()
    }

    override fun find(id: CardAuthorizationId): CardAuthorization? = select("WHERE id = :id", id)

    override fun findForUpdate(id: CardAuthorizationId): CardAuthorization? = select("WHERE id = :id FOR UPDATE", id)

    override fun update(authorization: CardAuthorization) {
        val updated =
            jdbc
                .sql(
                    """
                    UPDATE payments.card_authorization SET status = :status, valid_until = :validUntil,
                        terminal_id = :terminal, acquirer = :acquirer, nsu = :nsu,
                        authorization_code = :authorization, brand = :brand, last4 = :last4,
                        provider_payment_id = :providerPayment, captured_amount = :captured, released_amount = :released, updated_at = :updatedAt,
                        version = version + 1
                    WHERE id = :id
                    """.trimIndent(),
                ).param("id", authorization.id.value)
                .param("status", authorization.status.name)
                .param("validUntil", authorization.validUntil?.utc(), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("terminal", authorization.terminalId, Types.VARCHAR)
                .param("acquirer", authorization.acquirer, Types.VARCHAR)
                .param("nsu", authorization.nsu, Types.VARCHAR)
                .param("authorization", authorization.authorizationCode, Types.VARCHAR)
                .param("brand", authorization.brand, Types.VARCHAR)
                .param("last4", authorization.last4, Types.CHAR)
                .param("providerPayment", authorization.providerPaymentId, Types.VARCHAR)
                .param("captured", authorization.capturedAmount.amount)
                .param("released", authorization.releasedAmount.amount)
                .param("updatedAt", authorization.updatedAt.utc())
                .update()
        check(updated == 1) { "A pré-autorização ${authorization.id} não existe" }
        authorization.versioned(authorization.version + 1)
    }

    override fun overdue(
        now: Instant,
        limit: Int,
    ): List<CardAuthorizationId> =
        jdbc
            .sql(
                "SELECT id FROM payments.card_authorization WHERE mode = 'TEF' AND status = 'PENDING' " +
                    "AND report_expires_at <= :now ORDER BY report_expires_at, id LIMIT :limit",
            ).param("now", now.utc())
            .param("limit", limit)
            .query { rs, _ -> CardAuthorizationId(checkNotNull(rs.getObject("id", UUID::class.java))) }
            .list()

    override fun toReview(
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<CardAuthorization> =
        jdbc
            .sql(
                "$SELECT WHERE status = 'AUTHORIZED' AND valid_until < :to " +
                    "AND (valid_until >= :from OR mode = 'SMART_POS') ORDER BY valid_until, id LIMIT :limit",
            ).param("from", from.utc())
            .param("to", to.utc())
            .param("limit", limit)
            .query { rs, _ -> rs.authorization() }
            .list()

    private fun select(
        where: String,
        id: CardAuthorizationId,
    ): CardAuthorization? =
        jdbc
            .sql("$SELECT $where")
            .param("id", id.value)
            .query { rs, _ -> rs.authorization() }
            .optional()
            .orElse(null)

    private fun ResultSet.authorization() =
        CardAuthorization(
            CardAuthorizationId(checkNotNull(getObject("id", UUID::class.java))),
            PaymentPurpose(getString("purpose")),
            PaymentTarget(getString("target_type"), checkNotNull(getObject("target_id", UUID::class.java))),
            Money.of(getBigDecimal("amount")),
            CardMode.valueOf(getString("mode")),
            CardAuthorizationStatus.valueOf(getString("status")),
            checkNotNull(instant("report_expires_at")),
            instant("valid_until"),
            getString("terminal_id"),
            getString("acquirer"),
            getString("nsu"),
            getString("authorization_code"),
            getString("brand"),
            getString("last4"),
            getString("provider_payment_id"),
            Money.of(getBigDecimal("captured_amount")),
            Money.of(getBigDecimal("released_amount")),
            checkNotNull(instant("created_at")),
            getObject("created_by", UUID::class.java)?.let(::UserId),
            checkNotNull(instant("updated_at")),
            getLong("version"),
        )

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private companion object {
        const val SELECT =
            "SELECT id, purpose, target_type, target_id, amount, mode, status, report_expires_at, valid_until, " +
                "terminal_id, acquirer, nsu, authorization_code, brand, last4, provider_payment_id, captured_amount, " +
                "released_amount, " +
                "created_at, created_by, updated_at, version FROM payments.card_authorization"
    }
}

/** Os reportes do terminal sobre as pré-autorizações por SQL: só `INSERT` (*append-only*, RN-03). */
@Component
class JdbcCardAuthorizationReportStore(
    private val jdbc: JdbcClient,
) : CardAuthorizationReportStore {
    override fun add(report: CardAuthorizationReport) {
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization_report (id, authorization_id, kind, terminal_id, acquirer, nsu,
                    authorization_code, brand, last4, amount, result, outcome, decline_code, reported_by, reported_at,
                    source)
                VALUES (:id, :authorizationId, :kind, :terminal, :acquirer, :nsu, :authorization, :brand, :last4,
                    :amount, :result, :outcome, :declineCode, :reportedBy, :reportedAt, :source)
                """.trimIndent(),
            ).param("id", report.id)
            .param("authorizationId", report.authorizationId.value)
            .param("kind", report.kind.name)
            .param("terminal", report.terminalId)
            .param("acquirer", report.acquirer, Types.VARCHAR)
            .param("nsu", report.nsu, Types.VARCHAR)
            .param("authorization", report.authorizationCode, Types.VARCHAR)
            .param("brand", report.brand, Types.VARCHAR)
            .param("last4", report.last4, Types.CHAR)
            .param("amount", report.amount.amount)
            .param("result", report.result.name)
            .param("outcome", report.outcome.name)
            .param("declineCode", report.declineCode, Types.VARCHAR)
            .param("reportedBy", report.reportedBy?.value, Types.OTHER)
            .param("reportedAt", report.reportedAt.atOffset(ZoneOffset.UTC))
            .param("source", report.source.name)
            .update()
    }

    override fun providerReportExists(authorizationId: CardAuthorizationId): Boolean =
        jdbc
            .sql(
                "SELECT EXISTS (SELECT 1 FROM payments.card_authorization_report " +
                    "WHERE authorization_id = :authorization AND source = 'PROVIDER' AND kind = 'PRE_AUTHORIZATION')",
            ).param("authorization", authorizationId.value)
            .query(Boolean::class.java)
            .single()

    override fun find(
        terminalId: String,
        nsu: String,
        kind: CardAuthorizationReportKind,
    ): CardAuthorizationReport? =
        jdbc
            .sql(
                "SELECT id, authorization_id, kind, terminal_id, acquirer, nsu, authorization_code, brand, last4, " +
                    "amount, result, outcome, decline_code, reported_by, reported_at, source " +
                    "FROM payments.card_authorization_report " +
                    "WHERE terminal_id = :terminal AND nsu = :nsu AND kind = :kind",
            ).param("terminal", terminalId)
            .param("nsu", nsu)
            .param("kind", kind.name)
            .query { rs, _ ->
                CardAuthorizationReport(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    CardAuthorizationId(checkNotNull(rs.getObject("authorization_id", UUID::class.java))),
                    CardAuthorizationReportKind.valueOf(rs.getString("kind")),
                    rs.getString("terminal_id"),
                    rs.getString("acquirer"),
                    rs.getString("nsu"),
                    rs.getString("authorization_code"),
                    rs.getString("brand"),
                    rs.getString("last4"),
                    Money.of(rs.getBigDecimal("amount")),
                    CardResult.valueOf(rs.getString("result")),
                    CardReportOutcome.valueOf(rs.getString("outcome")),
                    rs.getString("decline_code"),
                    rs.getObject("reported_by", UUID::class.java)?.let(::UserId),
                    checkNotNull(rs.getObject("reported_at", OffsetDateTime::class.java)).toInstant(),
                    CardAuthorizationReportSource.valueOf(rs.getString("source")),
                )
            }.optional()
            .orElse(null)
}

private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
