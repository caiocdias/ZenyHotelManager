package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.SQLException
import java.util.UUID

/**
 * A migração do cancelamento da order no terminal (E24 do M7): o `CHECK` de `operation` aceita
 * `CANCEL_TERMINAL_OPERATION` sem tocar nas linhas que já existem, o índice único recusa o segundo cancelamento da
 * mesma intenção e o cancelamento convive com o pedido de início da operação da mesma intenção. Vale para o dono e
 * para o papel da aplicação.
 */
@IntegrationTest
class TerminalCancelMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the operation check accepts the cancellation and still refuses an unknown operation`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, insertIntent(), "CANCEL_TERMINAL_OPERATION") } shouldBe null
                sqlStateOf { insertRequest(client, insertIntent(), "ANY_OTHER") } shouldBe CHECK_VIOLATION
            }
        }
    }

    @Test
    fun `existing rows stay as they were`() {
        val intent = insertIntent()
        val id = insertRequest(owner, intent, "START_TERMINAL_OPERATION")
        val before = checksum(id)

        insertRequest(owner, intent, "CANCEL_TERMINAL_OPERATION")

        checksum(id) shouldBe before
    }

    @Test
    fun `one cancellation per intent, beside the start request`() {
        val intent = insertIntent()
        insertRequest(owner, intent, "START_TERMINAL_OPERATION")
        insertRequest(owner, intent, "CANCEL_TERMINAL_OPERATION")
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, intent, "CANCEL_TERMINAL_OPERATION") } shouldBe UNIQUE_VIOLATION
                sqlStateOf { insertRequest(client, insertIntent(), "CANCEL_TERMINAL_OPERATION") } shouldBe null
            }
        }
    }

    private fun checksum(id: UUID): String =
        owner
            .sql("SELECT CAST(t AS text) FROM payments.provider_request t WHERE id = :id")
            .param("id", id)
            .query(String::class.java)
            .single()

    private fun insertIntent(): UUID {
        val id = UuidV7.generate()
        owner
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

    private fun insertRequest(
        client: JdbcClient,
        intent: UUID,
        operation: String,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, payment_intent_id, idempotency_reference,
                    status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, :operation, 'FAKE_PSP', :intent, :reference, 'PENDING', 0, now(), false, now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("operation", operation)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun sqlStateOf(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: DataAccessException) {
            (e.rootCause as? SQLException)?.sqlState
        }

    private companion object {
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
    }
}
