package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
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
 * A tabela da operação de terminal e os `CHECK`s do id da order (D4 e D8 da E18 do M7): uma linha por intenção, com FK,
 * apelido e id do terminal nos formatos, o apelido, o id do terminal e a criação imutáveis, nunca apagada, o índice de
 * cadência; um pedido `START_TERMINAL_OPERATION` por intenção; o id da order aceito como `remote_ref` do pedido e do
 * registro de integração, e só no formato `ORD` + 1 a 32 letras maiúsculas ou dígitos. Tudo vale para o dono e para o
 * papel da aplicação.
 */
@IntegrationTest
class TerminalOperationMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `a row needs its intent and one row per intent`() {
        val intent = insertIntent()
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertOperation(client, UuidV7.generate()) } shouldBe FOREIGN_KEY_VIOLATION
            }
        }
        insertOperation(owner, intent)
        roles.forEach { (role, client) ->
            withClue(role) { sqlStateOf { insertOperation(client, intent) } shouldBe UNIQUE_VIOLATION }
        }
    }

    @Test
    fun `formats and coherence are checked`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "apelido minúsculo" to { insertOperation(client, insertIntent(), alias = "pos-1") },
                        "apelido com espaço" to { insertOperation(client, insertIntent(), alias = "POS 1") },
                        "apelido com 13 dígitos" to
                            { insertOperation(client, insertIntent(), alias = "P1234567890123") },
                        "id do terminal vazio" to { insertOperation(client, insertIntent(), ref = "") },
                        "id do terminal com espaço" to { insertOperation(client, insertIntent(), ref = "a b") },
                        "situação desconhecida" to
                            {
                                insertOperation(
                                    client,
                                    insertIntent(),
                                    born = "last_state = 'REFUNDED', last_final = true",
                                )
                            },
                        "situação sem final" to
                            { insertOperation(client, insertIntent(), born = "last_state = 'PENDING'") },
                        "final sem situação" to { insertOperation(client, insertIntent(), born = "last_final = true") },
                        "motivo desconhecido" to
                            { insertOperation(client, insertIntent(), born = "held_reason = 'ANY'") },
                        "verificações negativas" to { insertOperation(client, insertIntent(), born = "checks = -1") },
                    ).forEach { (name, insert) -> withClue(name) { sqlStateOf(insert) shouldBe CHECK_VIOLATION } }

                    // Mais que as colunas comportam: recusado pelo tamanho, antes dos CHECKs.
                    sqlStateOf { insertOperation(client, insertIntent(), alias = "A".repeat(33)) } shouldBe TOO_LONG
                    sqlStateOf { insertOperation(client, insertIntent(), ref = "T".repeat(65)) } shouldBe TOO_LONG

                    val valid = insertIntent()
                    insertOperation(
                        client,
                        valid,
                        alias = "POS_1-A",
                        ref = "PAX_A910__SMARTPOS1234567890",
                        born = "last_state = 'APPROVED', last_final = true, held_reason = 'MISMATCH', checks = 3",
                    )
                }
            }
        }
    }

    @Test
    fun `the alias, the terminal id and the creation never change but the cadence does`() {
        val intent = insertIntent()
        insertOperation(owner, intent)
        roles.forEach { (role, client) ->
            withClue(role) {
                listOf(
                    "terminal_alias = 'OTHER'",
                    "terminal_ref = 'OTHER_ID'",
                    "created_at = created_at - interval '1 day'",
                    "intent_id = '${UuidV7.generate()}'",
                ).forEach { change ->
                    withClue(change) { update(client, intent, change) shouldBe RESTRICT_VIOLATION }
                }
                update(
                    client,
                    intent,
                    "next_check_at = now(), checks = checks + 1, requested_at = now(), last_state = 'PENDING', " +
                        "last_final = false, held_reason = 'UNKNOWN_STATE'",
                ) shouldBe null
            }
        }
    }

    @Test
    fun `a row is never deleted`() {
        val intent = insertIntent()
        insertOperation(owner, intent)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf {
                    client
                        .sql(
                            "DELETE FROM payments.terminal_operation WHERE intent_id = :id",
                        ).param("id", intent)
                        .update()
                } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    @Test
    fun `the cadence index selects the due rows by next check`() {
        owner
            .sql(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'payments' AND tablename = 'terminal_operation' " +
                    "AND indexname = 'terminal_operation_next_idx'",
            ).query(Long::class.java)
            .single() shouldBe 1L
    }

    @Test
    fun `one terminal request per intent and the order id is a remote reference of the request`() {
        val intent = insertIntent()
        insertRequest(owner, intent)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, intent) } shouldBe UNIQUE_VIOLATION
                // Outras intenções seguem livres.
                insertRequest(client, insertIntent())
                listOf("ORD01J9ABCDEFG0123456789", "ORD1", "ORD" + "9".repeat(32)).forEach { orderId ->
                    val request = insertRequest(owner, insertIntent())
                    withClue(orderId) { update(client, request, sent(orderId)) shouldBe null }
                }
                listOf("ORD", "ORD-123", "ord01", "ORD01J9ABCDEFG012345678a").forEach {
                    val request = insertRequest(owner, insertIntent())
                    withClue(it) { update(client, request, sent(it)) shouldBe CHECK_VIOLATION }
                }
            }
        }
    }

    @Test
    fun `the order id is a remote reference of the integration record in the same formats`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                listOf("ORD01J9ABCDEFG0123456789", "ORD1", "ORD" + "9".repeat(32)).forEach {
                    withClue(it) { sqlStateOf { insertCall(client, it) } shouldBe null }
                }
                listOf("ORD", "ORD-123", "ord01").forEach {
                    withClue(it) { sqlStateOf { insertCall(client, it) } shouldBe CHECK_VIOLATION }
                }
            }
        }
    }

    private fun sent(remoteRef: String) = "status = 'SENT', remote_ref = '$remoteRef', sent_at = now()"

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

    private fun insertOperation(
        client: JdbcClient,
        intent: UUID,
        alias: String = "POS-1",
        ref: String = "PAX_A910__SMARTPOS1234567890",
        born: String? = null,
    ) {
        val columns =
            linkedMapOf(
                "intent_id" to ":intent",
                "terminal_alias" to ":alias",
                "terminal_ref" to ":ref",
                "next_check_at" to "now()",
                "checks" to "0",
                "created_at" to "now()",
            ) + born?.let(::assignments).orEmpty()
        client
            .sql(
                "INSERT INTO payments.terminal_operation (${columns.keys.joinToString()}) " +
                    "VALUES (${columns.values.joinToString()})",
            ).param("intent", intent)
            .param("alias", alias)
            .param("ref", ref)
            .update()
    }

    private fun insertRequest(
        client: JdbcClient,
        intent: UUID,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, payment_intent_id, idempotency_reference,
                    status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, 'START_TERMINAL_OPERATION', 'FAKE_PSP', :intent, :reference, 'PENDING', 0, now(), false,
                    now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun insertCall(
        client: JdbcClient,
        remoteRef: String,
    ) {
        client
            .sql(
                """
                INSERT INTO payments.integration_call (provider, operation, environment, outcome, http_status,
                    duration_ms, remote_ref, occurred_at)
                VALUES ('FAKE_PSP', 'startOperation', 'HOMOLOGATION', 'SUCCESS', 201, 5, :ref, now())
                """.trimIndent(),
            ).param("ref", remoteRef)
            .update()
    }

    /** `a = 1, b = 'x'` como mapa de coluna para valor SQL. */
    private fun assignments(sql: String): Map<String, String> =
        Regex("""(\w+) = ('[^']*'|[^,]+)""").findAll(sql).associate { it.groupValues[1] to it.groupValues[2].trim() }

    private fun update(
        client: JdbcClient,
        intent: UUID,
        change: String,
    ): String? =
        runCatching {
            if (change.startsWith("status")) {
                client.sql("UPDATE payments.provider_request SET $change WHERE id = :id").param("id", intent).update()
            } else {
                client
                    .sql("UPDATE payments.terminal_operation SET $change WHERE intent_id = :id")
                    .param("id", intent)
                    .update()
            }
        }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val TOO_LONG = "22001"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
