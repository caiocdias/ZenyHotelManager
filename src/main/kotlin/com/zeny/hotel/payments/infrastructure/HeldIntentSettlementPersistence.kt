// O nome do arquivo segue o plano (a persistência da resolução); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.FinalHeldIntentView
import com.zeny.hotel.payments.application.HeldIntentMethod
import com.zeny.hotel.payments.application.HeldIntentSettlementStore
import com.zeny.hotel.payments.application.HeldIntentSettlementView
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A resolução das intenções seguras já finais por SQL, na transação corrente (E40 do M7): `held_intent_settlement` só
 * recebe `INSERT` (*append-only*, RN-03). A lista repete a regra do `held` derivado: o Pix com a divergência que segura
 * e sem resolução limpa da E29 (a confirmada ou a encerrada sem item de dinheiro sem dono), e a venda Smart POS com a
 * operação segura; as duas não `PENDING` e sem resolução da E40.
 */
@Component
class JdbcHeldIntentSettlementStore(
    private val jdbc: JdbcClient,
) : HeldIntentSettlementStore {
    override fun add(settlement: HeldIntentSettlementView) {
        jdbc
            .sql(
                """
                INSERT INTO payments.held_intent_settlement (id, intent_id, outcome, hold_reason, intent_status,
                    reconciliation_item_id, reason, resolved_by, approved_by, resolved_at)
                VALUES (:id, :intent, :outcome, :holdReason, :status, :item, :reason, :resolvedBy, :approvedBy, :at)
                """.trimIndent(),
            ).param("id", settlement.id)
            .param("intent", settlement.intentId)
            .param("outcome", settlement.outcome.name)
            .param("holdReason", settlement.holdReason.name)
            .param("status", settlement.intentStatus.name)
            .param("item", settlement.reconciliationItemId, Types.OTHER)
            .param("reason", settlement.reason)
            .param("resolvedBy", settlement.resolvedBy)
            .param("approvedBy", settlement.approvedBy, Types.OTHER)
            .param("at", settlement.resolvedAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun exists(intentId: UUID): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM payments.held_intent_settlement WHERE intent_id = :intent)")
            .param("intent", intentId)
            .query(Boolean::class.java)
            .single()

    override fun finalHeld(
        after: UUID?,
        limit: Int,
    ): List<FinalHeldIntentView> {
        val cursor = if (after == null) "" else " WHERE h.id < :after"
        var statement =
            jdbc.sql(
                """
                SELECT h.id, h.provider, h.amount, h.created_at, h.status, h.method, h.reason
                  FROM (
                    SELECT i.id, i.provider, i.amount, i.created_at, i.status, 'PIX' AS method, d.kind AS reason
                      FROM payments.payment_intent i
                      JOIN LATERAL (SELECT x.kind FROM payments.confirmation_discrepancy x
                                     WHERE x.intent_id = i.id AND x.kind IN (:kinds)
                                     ORDER BY x.observed_at, x.id LIMIT 1) d ON true
                     WHERE i.status <> 'PENDING'
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_resolution r WHERE r.intent_id = i.id
                                          AND (r.action = 'CONFIRMED' OR r.reconciliation_item_id IS NULL))
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = i.id)
                    UNION ALL
                    SELECT i.id, i.provider, i.amount, i.created_at, i.status, 'SMART_POS', o.held_reason
                      FROM payments.payment_intent i
                      JOIN payments.terminal_operation o ON o.intent_id = i.id
                     WHERE i.status <> 'PENDING' AND o.held_reason IS NOT NULL AND i.card_authorization_id IS NULL
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_resolution r WHERE r.intent_id = i.id
                                          AND (r.action = 'CONFIRMED' OR r.reconciliation_item_id IS NULL))
                       AND NOT EXISTS (SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = i.id)
                  ) h$cursor
                 ORDER BY h.id DESC LIMIT :limit
                """.trimIndent(),
            )
        if (after != null) statement = statement.param("after", after)
        return statement
            .param("kinds", ConfirmationDiscrepancyKind.HOLDING_PENDING.map { it.name })
            .param("limit", limit)
            .query { rs, _ ->
                val method = HeldIntentMethod.valueOf(rs.getString("method"))
                val reason = rs.getString("reason")
                FinalHeldIntentView(
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    PaymentProviderCode(rs.getString("provider")),
                    method,
                    if (method == HeldIntentMethod.PIX) {
                        checkNotNull(HeldReason.of(ConfirmationDiscrepancyKind.valueOf(reason)))
                    } else {
                        HeldReason.valueOf(reason)
                    },
                    PaymentIntentStatus.valueOf(rs.getString("status")),
                    Money.of(rs.getBigDecimal("amount")),
                    checkNotNull(rs.getObject("created_at", OffsetDateTime::class.java)).toInstant(),
                )
            }.list()
    }
}
