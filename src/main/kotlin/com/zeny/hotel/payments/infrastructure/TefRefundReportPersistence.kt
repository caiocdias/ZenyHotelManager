// O nome do arquivo segue o plano (a persistência do reporte do estorno TEF); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.application.TefRefundReport
import com.zeny.hotel.payments.application.TefRefundReportStore
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Os reportes do terminal sobre os estornos TEF por SQL (E25 do M7): só `INSERT` (*append-only*, RN-03). */
@Component
class JdbcTefRefundReportStore(
    private val jdbc: JdbcClient,
) : TefRefundReportStore {
    override fun add(report: TefRefundReport) {
        jdbc
            .sql(
                """
                INSERT INTO payments.tef_refund_report (id, refund_id, terminal_id, acquirer, nsu, authorization_code,
                    brand, last4, amount, result, outcome, decline_code, reported_by, reported_at)
                VALUES (:id, :refundId, :terminal, :acquirer, :nsu, :authorization, :brand, :last4, :amount, :result,
                    :outcome, :declineCode, :reportedBy, :reportedAt)
                """.trimIndent(),
            ).param("id", report.id)
            .param("refundId", report.refundId)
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
            .update()
    }

    override fun find(
        terminalId: String,
        nsu: String,
    ): TefRefundReport? =
        jdbc
            .sql(
                "SELECT id, refund_id, terminal_id, acquirer, nsu, authorization_code, brand, last4, amount, result, " +
                    "outcome, decline_code, reported_by, reported_at FROM payments.tef_refund_report " +
                    "WHERE terminal_id = :terminal AND nsu = :nsu",
            ).param("terminal", terminalId)
            .param("nsu", nsu)
            .query { rs, _ ->
                TefRefundReport(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    checkNotNull(rs.getObject("refund_id", UUID::class.java)),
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
                )
            }.optional()
            .orElse(null)
}
