// O nome do arquivo segue o plano (a persistência da operação de terminal); a classe segue o padrão `Jdbc<Porta>`.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.application.NewTerminalOperationRow
import com.zeny.hotel.payments.application.TerminalOperationRecord
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/**
 * As operações de terminal por SQL, na transação corrente (D8 da E18 do M7): `payments.terminal_operation` nasce com a
 * intenção; o apelido, o id do terminal e a criação nunca mudam (o banco recusa).
 */
@Component
class JdbcTerminalOperationStore(
    private val jdbc: JdbcClient,
) : TerminalOperationStore {
    override fun add(row: NewTerminalOperationRow) {
        jdbc
            .sql(
                """
                INSERT INTO payments.terminal_operation
                    (intent_id, terminal_alias, terminal_ref, next_check_at, checks, created_at)
                VALUES (:intent, :alias, :ref, :nextCheckAt, 0, :createdAt)
                """.trimIndent(),
            ).param("intent", row.intentId.value)
            .param("alias", row.terminalAlias)
            .param("ref", row.terminalRef)
            .param("nextCheckAt", row.nextCheckAt.atOffset(ZoneOffset.UTC))
            .param("createdAt", row.createdAt.atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun find(intentId: PaymentIntentId): TerminalOperationRecord? =
        jdbc
            .sql(
                """
                SELECT t.terminal_alias, t.terminal_ref, r.id, r.status
                  FROM payments.terminal_operation t
                  JOIN payments.provider_request r
                    ON r.payment_intent_id = t.intent_id AND r.operation = 'START_TERMINAL_OPERATION'
                 WHERE t.intent_id = :intent
                """.trimIndent(),
            ).param("intent", intentId.value)
            .query { rs, _ ->
                TerminalOperationRecord(
                    intentId,
                    rs.getString("terminal_alias"),
                    rs.getString("terminal_ref"),
                    checkNotNull(rs.getObject("id", UUID::class.java)),
                    ProviderRequestStatus.valueOf(rs.getString("status")),
                )
            }.optional()
            .orElse(null)
}
