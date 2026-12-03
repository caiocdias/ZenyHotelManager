package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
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
 * A migração da resolução das intenções seguras (E29 do M7, D2): a tabela é *append-only* para o dono e para o papel da
 * aplicação, uma resolução por intenção e o `CHECK` da ação, do motivo da segura e do item da confirmação.
 */
@IntegrationTest
class HeldIntentResolutionMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the table is append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.held_intent_resolution"
        val id = insert(owner, intent(owner), "CLOSED")

        listOf(
            "UPDATE payments.held_intent_resolution SET reason = 'outro motivo' WHERE id = '$id'",
            "DELETE FROM payments.held_intent_resolution WHERE id = '$id'",
        ).forEach { sql ->
            withClue("aplicação: $sql") { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
            withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
        }
    }

    @Test
    fun `there is one resolution per intent`() {
        roles.forEach { (role, client) ->
            val intent = intent(owner)
            insert(client, intent, "CLOSED")
            withClue(role) { sqlStateOf { insert(client, intent, "CLOSED") } shouldBe UNIQUE_VIOLATION }
        }
    }

    @Test
    fun `the checks refuse an unknown action or hold reason, a short reason and a confirmation with no item`() {
        val rejected =
            mapOf<String, (JdbcClient) -> Unit>(
                "unknown action" to { c -> insert(c, intent(owner), "OTHER") },
                "unknown hold reason" to { c -> insert(c, intent(owner), "CLOSED", holdReason = "OTHER") },
                "short reason" to { c -> insert(c, intent(owner), "CLOSED", reason = "ab") },
                "confirmation with no item" to { c -> insert(c, intent(owner), "CONFIRMED", item = false) },
            )

        roles.forEach { (role, client) ->
            rejected.forEach { (name, statement) ->
                withClue("$role: $name") { sqlStateOf { statement(client) } shouldBe CHECK_VIOLATION }
            }
        }
    }

    @Test
    fun `every hold reason and both actions are accepted`() {
        listOf("AMOUNT_MISMATCH", "DUPLICATE_END_TO_END_ID", "MISMATCH", "UNKNOWN_STATE", "ORDER_NOT_RECORDED")
            .forEach { insert(jdbc, intent(owner), "CLOSED", holdReason = it) }
        insert(jdbc, intent(owner), "CONFIRMED")
    }

    private fun intent(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, expires_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'FAKE_PSP', 'PENDING',
                    :reference, now(), now() + interval '5 minutes', 0)
                """.trimIndent(),
            ).param("id", id)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun run(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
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

    private fun item(
        client: JdbcClient,
        run: UUID,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.reconciliation_item (id, run_id, result, divergence_key, transaction_kind,
                    provider_reference, provider_amount, provider_occurred_at)
                VALUES (:id, :run, 'TRANSACTION_WITHOUT_PAYMENT', :key, 'PIX', 'E12345678202612011005abcdefghijk',
                    10.00, now())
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
        intent: UUID,
        action: String,
        holdReason: String = "AMOUNT_MISMATCH",
        reason: String = "Conferido com o extrato.",
        item: Boolean = true,
    ): UUID {
        val id = UuidV7.generate()
        val run = run(owner)
        val itemId = if (item) item(owner, run) else null
        client
            .sql(
                """
                INSERT INTO payments.held_intent_resolution (id, intent_id, action, hold_reason, reconciliation_run_id,
                    reconciliation_item_id, reason, resolved_by, resolved_at)
                VALUES (:id, :intent, :action, :holdReason, :run, :item, :reason, gen_random_uuid(), now())
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("action", action)
            .param("holdReason", holdReason)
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
        const val UNIQUE_VIOLATION = "23505"
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
