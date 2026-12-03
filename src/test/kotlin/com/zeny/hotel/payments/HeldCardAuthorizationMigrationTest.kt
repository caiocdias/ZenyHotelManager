package com.zeny.hotel.payments

import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.SQLException
import java.util.UUID

/**
 * A migração da resolução das pré-autorizações seguras (E30 do M7): a tabela é *append-only* para o dono e para o papel
 * da aplicação, aceita mais de uma resolução por pré-autorização e o `CHECK` da ação, do motivo, das situações e do
 * item da captura recusa o resto.
 */
@IntegrationTest
class HeldCardAuthorizationMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the table is append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.held_card_authorization_resolution"
        val id = insert(owner, authorization())

        listOf(
            "UPDATE payments.held_card_authorization_resolution SET reason = 'outro motivo' WHERE id = '$id'",
            "DELETE FROM payments.held_card_authorization_resolution WHERE id = '$id'",
        ).forEach { sql ->
            withClue("aplicação: $sql") { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
            withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
        }
    }

    @Test
    fun `a pre-authorization may be resolved more than once`() {
        val authorization = authorization()
        insert(jdbc, authorization, after = "AUTHORIZED", action = "CONFIRMED")
        insert(jdbc, authorization, before = "AUTHORIZED", after = "RELEASED")
    }

    @Test
    fun `the checks refuse what the resolution never writes`() {
        val rejected =
            mapOf<String, (JdbcClient) -> Unit>(
                "unknown action" to { c -> insert(c, authorization(), action = "OTHER") },
                "unknown hold reason" to { c -> insert(c, authorization(), holdReason = "AMOUNT_MISMATCH") },
                "status before" to { c -> insert(c, authorization(), before = "DECLINED") },
                "status after" to { c -> insert(c, authorization(), after = "PENDING") },
                "short reason" to { c -> insert(c, authorization(), reason = "ab") },
                "capture with no item" to { c -> insert(c, authorization(), after = "CAPTURED", item = false) },
            )

        roles.forEach { (role, client) ->
            rejected.forEach { (name, statement) ->
                withClue("$role: $name") { sqlStateOf { statement(client) } shouldBe CHECK_VIOLATION }
            }
        }
    }

    @Test
    fun `every hold reason and the capture with its item are accepted`() {
        listOf("MISMATCH", "UNKNOWN_STATE", "ORDER_NOT_RECORDED").forEach {
            insert(jdbc, authorization(), holdReason = it)
        }
        insert(jdbc, authorization(), before = "AUTHORIZED", after = "CAPTURED", action = "CONFIRMED", item = true)
    }

    private fun authorization(): UUID {
        val id = UuidV7.generate()
        owner
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, 'SMART_POS', 'PENDING',
                    now() + interval '5 minutes', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    private fun run(): UUID {
        val id = UuidV7.generate()
        owner
            .sql(
                """
                INSERT INTO payments.reconciliation_run (id, provider, include_unassigned, source, period_from,
                    period_to, timezone, window_start, window_end, transaction_count, out_of_scope_count,
                    matched_count, divergence_count, executed_at)
                VALUES (:id, 'FAKE_PSP', false, 'PROVIDER', DATE '2026-12-01', DATE '2026-12-01', 'America/Sao_Paulo',
                    TIMESTAMPTZ '2026-12-01 00:00-03', TIMESTAMPTZ '2026-12-02 00:00-03', 0, 0, 0, 0, now())
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    private fun item(run: UUID): UUID {
        val id = UuidV7.generate()
        owner
            .sql(
                """
                INSERT INTO payments.reconciliation_item (id, run_id, result, divergence_key, transaction_kind,
                    provider_reference, provider_amount, provider_occurred_at)
                VALUES (:id, :run, 'TRANSACTION_WITHOUT_PAYMENT', :key, 'CARD', 'PAY123', 10.00, now())
                """.trimIndent(),
            ).param("id", id)
            .param("run", run)
            .param("key", "v1:TRANSACTION_WITHOUT_PAYMENT:$id")
            .update()
        return id
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun insert(
        client: JdbcClient,
        authorization: UUID,
        action: String = "CLOSED",
        holdReason: String = "UNKNOWN_STATE",
        before: String = "PENDING",
        after: String = "DECLINED",
        reason: String = "Conferido com o extrato.",
        item: Boolean = false,
    ): UUID {
        val id = UuidV7.generate()
        val run = run()
        val itemId = if (item) item(run) else null
        client
            .sql(
                """
                INSERT INTO payments.held_card_authorization_resolution (id, authorization_id, action, hold_reason,
                    status_before, status_after, reconciliation_run_id, reconciliation_item_id, reason, resolved_by,
                    resolved_at)
                VALUES (:id, :authorization, :action, :holdReason, :before, :after, :run, :item, :reason,
                    gen_random_uuid(), now())
                """.trimIndent(),
            ).param("id", id)
            .param("authorization", authorization)
            .param("action", action)
            .param("holdReason", holdReason)
            .param("before", before)
            .param("after", after)
            .param("run", run)
            .param("item", itemId, java.sql.Types.OTHER)
            .param("reason", reason)
            .update()
        return id
    }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val CHECK_VIOLATION = "23514"
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
