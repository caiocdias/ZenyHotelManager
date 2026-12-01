package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException
import java.util.UUID

/**
 * A migração da pré-autorização no Smart POS (D6 da E23 do M7): as pré-autorizações TEF que já existem seguem válidas e
 * intactas; o modo `SMART_POS` é aceito, com o NSU exigido só no TEF e o id do pagamento só no Smart POS; a tabela
 * `payments.terminal_authorization` tem uma linha por pré-autorização, formatos, colunas fixas e nunca é apagada. Tudo
 * vale para o dono do banco e para o papel da aplicação.
 */
@IntegrationTest
class TerminalAuthorizationMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the existing TEF authorizations stay valid and unchanged after the migration`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val pending = insertAuthorization(database, status = "PENDING")
            val authorized = insertAuthorization(database, status = "AUTHORIZED", approved = true)
            val before = listOf(pending, authorized).associateWith { checksum(database, it) }

            migrateTo(MigrationVersion.LATEST)

            before.forEach { (id, checksum) -> checksum(database, id) shouldBe checksum }
            database
                .sql(
                    "SELECT bool_and(convalidated) FROM pg_constraint " +
                        "WHERE conrelid = 'payments.card_authorization'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe true
        }
    }

    @Test
    fun `the Smart POS mode is accepted and an unknown mode is not`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                insertAuthorization(client, mode = "SMART_POS")
                insertAuthorization(client, mode = "TEF")
                sqlStateOf { insertAuthorization(client, mode = "ANY") } shouldBe CHECK_VIOLATION
            }
        }
    }

    @Test
    fun `the NSU is demanded only in the TEF and the payment id only in the Smart POS`() {
        val rejected =
            mapOf(
                "TEF approved without NSU" to { c: JdbcClient ->
                    insertAuthorization(c, status = "AUTHORIZED", approved = true, nsu = null)
                },
                "TEF approved with a payment id" to { c: JdbcClient ->
                    insertAuthorization(c, status = "AUTHORIZED", approved = true, paymentId = "PAY123")
                },
                "Smart POS approved without a payment id" to { c: JdbcClient ->
                    insertAuthorization(c, mode = "SMART_POS", status = "AUTHORIZED", approved = true, nsu = null)
                },
                "Smart POS pending with a payment id" to { c: JdbcClient ->
                    insertAuthorization(c, mode = "SMART_POS", paymentId = "PAY123")
                },
                "payment id lowercase" to { c: JdbcClient ->
                    insertAuthorization(
                        c,
                        mode = "SMART_POS",
                        status = "AUTHORIZED",
                        approved = true,
                        nsu = null,
                        paymentId = "pay123",
                    )
                },
                "payment id too long" to { c: JdbcClient ->
                    insertAuthorization(
                        c,
                        mode = "SMART_POS",
                        status = "AUTHORIZED",
                        approved = true,
                        nsu = null,
                        paymentId = "P".repeat(41),
                    )
                },
            )
        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") {
                        sqlStateOf { statement(client) }.let { it == CHECK_VIOLATION || it == TOO_LONG } shouldBe true
                    }
                }
                insertAuthorization(
                    client,
                    mode = "SMART_POS",
                    status = "AUTHORIZED",
                    approved = true,
                    nsu = null,
                    paymentId = "PAY123",
                )
                insertAuthorization(client, status = "AUTHORIZED", approved = true)
            }
        }
    }

    @Test
    fun `a terminal authorization needs its authorization and one row per authorization`() {
        val authorization = insertAuthorization(owner, mode = "SMART_POS")
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertTerminal(client, UuidV7.generate()) } shouldBe FOREIGN_KEY_VIOLATION
            }
        }
        insertTerminal(owner, authorization)
        roles.forEach { (role, client) ->
            withClue(role) { sqlStateOf { insertTerminal(client, authorization) } shouldBe UNIQUE_VIOLATION }
        }
    }

    @Test
    fun `formats and coherence of the terminal authorization are checked`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "apelido minúsculo" to { insertTerminal(client, newSmartPos(), alias = "pos-1") },
                        "apelido com 13 dígitos" to { insertTerminal(client, newSmartPos(), alias = "P1234567890123") },
                        "id do terminal com espaço" to { insertTerminal(client, newSmartPos(), ref = "a b") },
                        "situação desconhecida" to
                            { insertTerminal(client, newSmartPos(), "last_state = 'UNKNOWN', last_final = true") },
                        "situação sem final" to { insertTerminal(client, newSmartPos(), "last_state = 'PENDING'") },
                        "final sem situação" to { insertTerminal(client, newSmartPos(), "last_final = true") },
                        "motivo desconhecido" to { insertTerminal(client, newSmartPos(), "held_reason = 'ANY'") },
                        "verificações negativas" to { insertTerminal(client, newSmartPos(), "checks = -1") },
                    ).forEach { (name, insert) -> withClue(name) { sqlStateOf(insert) shouldBe CHECK_VIOLATION } }
                    sqlStateOf { insertTerminal(client, newSmartPos(), alias = "A".repeat(33)) } shouldBe TOO_LONG

                    listOf("MISMATCH", "UNKNOWN_STATE", "ORDER_NOT_RECORDED").forEach { reason ->
                        insertTerminal(client, newSmartPos(), "held_reason = '$reason'")
                    }
                    insertTerminal(
                        client,
                        newSmartPos(),
                        "last_state = 'AUTHORIZED', last_final = false, checks = 3",
                        alias = "POS_1-A",
                        ref = "PAX_A910__SMARTPOS1234567890",
                    )
                }
            }
        }
    }

    @Test
    fun `the alias, the terminal id and the creation never change but the cadence does`() {
        val authorization = insertAuthorization(owner, mode = "SMART_POS")
        insertTerminal(owner, authorization)
        roles.forEach { (role, client) ->
            withClue(role) {
                listOf(
                    "terminal_alias = 'OTHER'",
                    "terminal_ref = 'OTHER_ID'",
                    "created_at = created_at - interval '1 day'",
                    "authorization_id = '${UuidV7.generate()}'",
                ).forEach { change ->
                    withClue(change) { updateTerminal(client, authorization, change) shouldBe RESTRICT_VIOLATION }
                }
                updateTerminal(
                    client,
                    authorization,
                    "next_check_at = now(), checks = checks + 1, requested_at = now(), last_state = 'AUTHORIZED', " +
                        "last_final = false, held_reason = 'UNKNOWN_STATE'",
                ) shouldBe null
            }
        }
    }

    @Test
    fun `a terminal authorization row is never deleted`() {
        val authorization = insertAuthorization(owner, mode = "SMART_POS")
        insertTerminal(owner, authorization)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf {
                    client
                        .sql("DELETE FROM payments.terminal_authorization WHERE authorization_id = :id")
                        .param("id", authorization)
                        .update()
                } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    private fun newSmartPos(): UUID = insertAuthorization(owner, mode = "SMART_POS")

    private fun checksum(
        client: JdbcClient,
        id: UUID,
    ): String =
        client
            .sql(
                "SELECT concat_ws('|', mode, status, amount, terminal_id, nsu, valid_until, version) " +
                    "FROM payments.card_authorization WHERE id = :id",
            ).param("id", id)
            .query(String::class.java)
            .single()

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_termauth_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
        owner.sql("CREATE DATABASE $name").update()
        try {
            val postgres = PostgresContainer.instance
            val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_PORT)}/$name"
            val dataSource =
                DriverManagerDataSource(url, PostgresContainer.ownerUsername, PostgresContainer.ownerPassword)
            block(JdbcClient.create(dataSource)) { version ->
                Flyway
                    .configure()
                    .configuration(flyway.configuration)
                    .dataSource(dataSource)
                    .target(version)
                    .load()
                    .migrate()
            }
        } finally {
            owner.sql("DROP DATABASE $name WITH (FORCE)").update()
        }
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun insertAuthorization(
        client: JdbcClient,
        mode: String = "TEF",
        status: String = "PENDING",
        approved: Boolean = false,
        nsu: String? = if (approved) "NSU1" else null,
        paymentId: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        val terminal = if (approved) "'T-01'" else "NULL"
        val validUntil = if (approved) "now() + interval '7 days'" else "NULL"
        val columns = if (paymentId == null) "" else ", provider_payment_id"
        val values = if (paymentId == null) "" else ", :paymentId"
        val statement =
            client
                .sql(
                    """
                    INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                        report_expires_at, valid_until, terminal_id, nsu, created_at, updated_at, version$columns)
                    VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, :mode, :status,
                        now() + interval '15 minutes', $validUntil, $terminal, :nsu, now(), now(), 0$values)
                    """.trimIndent(),
                ).param("id", id)
                .param("mode", mode)
                .param("status", status)
                .param("nsu", nsu, java.sql.Types.VARCHAR)
        (if (paymentId == null) statement else statement.param("paymentId", paymentId)).update()
        return id
    }

    private fun insertTerminal(
        client: JdbcClient,
        authorization: UUID,
        born: String? = null,
        alias: String = "POS-1",
        ref: String = "PAX_A910__SMARTPOS1234567890",
    ) {
        val columns =
            linkedMapOf(
                "authorization_id" to ":authorization",
                "terminal_alias" to ":alias",
                "terminal_ref" to ":ref",
                "next_check_at" to "now()",
                "checks" to "0",
                "created_at" to "now()",
            ) + born?.let(::assignments).orEmpty()
        client
            .sql(
                "INSERT INTO payments.terminal_authorization (${columns.keys.joinToString()}) " +
                    "VALUES (${columns.values.joinToString()})",
            ).param("authorization", authorization)
            .param("alias", alias)
            .param("ref", ref)
            .update()
    }

    /** `a = 1, b = 'x'` como mapa de coluna para valor SQL. */
    private fun assignments(sql: String): Map<String, String> =
        Regex("""(\w+) = ('[^']*'|[^,]+)""").findAll(sql).associate { it.groupValues[1] to it.groupValues[2].trim() }

    private fun updateTerminal(
        client: JdbcClient,
        authorization: UUID,
        change: String,
    ): String? =
        runCatching {
            client
                .sql("UPDATE payments.terminal_authorization SET $change WHERE authorization_id = :id")
                .param("id", authorization)
                .update()
        }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val PREVIOUS_VERSION = "2026.12.01.1200"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val TOO_LONG = "22001"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
