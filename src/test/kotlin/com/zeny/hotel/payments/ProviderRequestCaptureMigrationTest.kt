package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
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
 * O pedido da captura da pré-autorização Smart POS (D3 da E26 do M7): as linhas das seis operações que já existem
 * seguem válidas, `CAPTURE_TERMINAL_AUTHORIZATION` tem como dono a intenção (a pré-autorização como dono é recusada) e
 * há um pedido de captura por intenção. Vale para o dono do banco e para o papel da aplicação.
 */
@IntegrationTest
class ProviderRequestCaptureMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the existing requests of the six operations stay valid and unchanged after the migration`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val authorization = insertAuthorization(database)
            val intent = insertIntent(database)
            val rows =
                INTENT_OPERATIONS.map { it to insertRequest(database, it, intent = intent) } +
                    AUTHORIZATION_OPERATIONS.map { it to insertRequest(database, it, authorization = authorization) }
            val before = rows.associate { (operation, id) -> operation to checksum(database, id) }

            migrateTo(MigrationVersion.LATEST)

            rows.forEach { (operation, id) ->
                withClue(
                    operation,
                ) { checksum(database, id) shouldBe before[operation] }
            }
            database
                .sql(
                    "SELECT bool_and(convalidated) FROM pg_constraint " +
                        "WHERE conrelid = 'payments.provider_request'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe true
            database
                .sql("SELECT count(*) FROM payments.provider_request")
                .query(Long::class.java)
                .single() shouldBe rows.size.toLong()
        }
    }

    @Test
    fun `the capture request is accepted with the intent as owner and refused with the authorization`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, CAPTURE, intent = insertIntent(owner)) } shouldBe null
                sqlStateOf {
                    insertRequest(client, CAPTURE, authorization = insertAuthorization(owner))
                } shouldBe CHECK_VIOLATION
                sqlStateOf {
                    insertRequest(
                        client,
                        CAPTURE,
                        intent = insertIntent(owner),
                        authorization = insertAuthorization(owner),
                    )
                } shouldBe CHECK_VIOLATION
                sqlStateOf { insertRequest(client, CAPTURE) } shouldBe CHECK_VIOLATION
            }
        }
    }

    @Test
    fun `the second capture request of the same intent is refused by the index`() {
        val intent = insertIntent(owner)
        insertRequest(owner, CAPTURE, intent = intent)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, CAPTURE, intent = intent) } shouldBe UNIQUE_VIOLATION
            }
        }
    }

    @Test
    fun `the capture request does not block the other operations of the same intent`() {
        val intent = insertIntent(owner)
        insertRequest(owner, CAPTURE, intent = intent)
        sqlStateOf { insertRequest(owner, "START_TERMINAL_OPERATION", intent = intent) } shouldBe null
    }

    private fun checksum(
        client: JdbcClient,
        id: UUID,
    ): String =
        client
            .sql(
                "SELECT concat_ws('|', operation, provider, payment_intent_id, card_authorization_id, " +
                    "idempotency_reference, status, attempts, in_flight, version) " +
                    "FROM payments.provider_request WHERE id = :id",
            ).param("id", id)
            .query(String::class.java)
            .single()

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_capture_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private fun insertIntent(client: JdbcClient): UUID {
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

    private fun insertAuthorization(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 100.00, 'TEF', 'PENDING',
                    now() + interval '1 day', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    /** Um pedido gravado por SQL, pendente e sem marca; as colunas dos donos só entram se vierem. */
    private fun insertRequest(
        client: JdbcClient,
        operation: String,
        intent: UUID? = null,
        authorization: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        val ownerColumns = if (authorization == null) "" else ", card_authorization_id"
        val ownerValues = if (authorization == null) "" else ", :authorization"
        val statement =
            client
                .sql(
                    """
                    INSERT INTO payments.provider_request (id, operation, provider, payment_intent_id,
                        idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at,
                        version$ownerColumns)
                    VALUES (:id, :operation, 'FAKE_PSP', :intent, :reference, 'PENDING', 0, now(), false, now(), now(),
                        0$ownerValues)
                    """.trimIndent(),
                ).param("id", id)
                .param("operation", operation)
                .param("intent", intent)
                .param("reference", PaymentIdentifiers.newServerReference())
        (if (authorization == null) statement else statement.param("authorization", authorization)).update()
        return id
    }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val PREVIOUS_VERSION = "2026.12.01.1400"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val CAPTURE = "CAPTURE_TERMINAL_AUTHORIZATION"
        val INTENT_OPERATIONS =
            listOf("CREATE_PIX_CHARGE", "START_TERMINAL_OPERATION", "CANCEL_TERMINAL_OPERATION")
        val AUTHORIZATION_OPERATIONS = listOf("START_TERMINAL_AUTHORIZATION", "CANCEL_TERMINAL_AUTHORIZATION")
    }
}
