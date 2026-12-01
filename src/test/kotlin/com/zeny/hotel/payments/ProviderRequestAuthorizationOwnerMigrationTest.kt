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
 * O dono pré-autorização do pedido ao provedor (D4 da E23 do M7): os pedidos antigos seguem válidos depois da
 * migração, o `CHECK` de dono recusa nenhum e os dois, as operações novas exigem a pré-autorização e as antigas, a
 * intenção, um pedido de cada operação nova por pré-autorização, e o dono nunca muda. Vale para o dono do banco e para
 * o papel da aplicação.
 */
@IntegrationTest
class ProviderRequestAuthorizationOwnerMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the existing requests stay valid and unchanged after the migration`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val intent = insertIntent(database)
            val operations = OLD_OPERATIONS.associateWith { insertRequest(database, intent, it) }
            val before = operations.mapValues { (_, id) -> checksum(database, id) }

            migrateTo(MigrationVersion.LATEST)

            operations.forEach { (operation, id) ->
                withClue(operation) { checksum(database, id) shouldBe before.getValue(operation) }
            }
            database
                .sql(
                    "SELECT bool_and(convalidated) FROM pg_constraint " +
                        "WHERE conrelid = 'payments.provider_request'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe true
            database
                .sql("SELECT count(*) FROM payments.provider_request WHERE card_authorization_id IS NULL")
                .query(Long::class.java)
                .single() shouldBe OLD_OPERATIONS.size.toLong()
        }
    }

    @Test
    fun `the owner check refuses no owner and both owners`() {
        val intent = insertIntent()
        val authorization = insertAuthorization()
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, null, "START_TERMINAL_OPERATION") } shouldBe CHECK_VIOLATION
                sqlStateOf { insertRequest(client, null, "START_TERMINAL_AUTHORIZATION") } shouldBe CHECK_VIOLATION
                sqlStateOf {
                    insertRequest(client, intent, "START_TERMINAL_AUTHORIZATION", authorization)
                } shouldBe CHECK_VIOLATION
                sqlStateOf {
                    insertRequest(client, intent, "START_TERMINAL_OPERATION", authorization)
                } shouldBe CHECK_VIOLATION
            }
        }
    }

    @Test
    fun `the new operations demand the authorization and the old ones demand the intent`() {
        val intent = insertIntent()
        val authorization = insertAuthorization()
        roles.forEach { (role, client) ->
            withClue(role) {
                NEW_OPERATIONS.forEach { operation ->
                    withClue(operation) {
                        sqlStateOf { insertRequest(client, intent, operation) } shouldBe CHECK_VIOLATION
                    }
                }
                OLD_OPERATIONS.forEach { operation ->
                    withClue(operation) {
                        sqlStateOf { insertRequest(client, null, operation, authorization) } shouldBe CHECK_VIOLATION
                    }
                }
                sqlStateOf { insertRequest(client, null, "ANY_OTHER", authorization) } shouldBe CHECK_VIOLATION
            }
        }
    }

    @Test
    fun `one request of each new operation per authorization, and the authorization must exist`() {
        val authorization = insertAuthorization()
        NEW_OPERATIONS.forEach { operation ->
            insertRequest(owner, null, operation, authorization)
            roles.forEach { (role, client) ->
                withClue("$role $operation") {
                    sqlStateOf { insertRequest(client, null, operation, authorization) } shouldBe UNIQUE_VIOLATION
                    sqlStateOf { insertRequest(client, null, operation, insertAuthorization()) } shouldBe null
                    sqlStateOf { insertRequest(client, null, operation, UuidV7.generate()) } shouldBe
                        FOREIGN_KEY_VIOLATION
                }
            }
        }
    }

    @Test
    fun `the owner of a request never changes`() {
        val authorization = insertAuthorization()
        val other = insertAuthorization()
        val intent = insertIntent()
        val request = insertRequest(owner, null, "START_TERMINAL_AUTHORIZATION", authorization)
        val sale = insertRequest(owner, intent, "START_TERMINAL_OPERATION")
        roles.forEach { (role, client) ->
            withClue(role) {
                update(client, request, "card_authorization_id = '$other'") shouldBe RESTRICT_VIOLATION
                update(client, sale, "card_authorization_id = '$authorization'") shouldBe RESTRICT_VIOLATION
                update(client, sale, "payment_intent_id = '${insertIntent()}'") shouldBe RESTRICT_VIOLATION
            }
        }
    }

    private fun checksum(
        client: JdbcClient,
        id: UUID,
    ): String =
        client
            .sql(
                "SELECT concat_ws('|', operation, provider, payment_intent_id, refund_id, idempotency_reference, " +
                    "status, attempts, in_flight, version) FROM payments.provider_request WHERE id = :id",
            ).param("id", id)
            .query(String::class.java)
            .single()

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_owner_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private fun insertIntent(client: JdbcClient = owner): UUID {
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

    private fun insertAuthorization(): UUID {
        val id = UuidV7.generate()
        owner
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

    /** Um pedido gravado por SQL, pendente e sem marca; a coluna da pré-autorização só entra se ela vier. */
    private fun insertRequest(
        client: JdbcClient,
        intent: UUID?,
        operation: String,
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

    private fun update(
        client: JdbcClient,
        request: UUID,
        change: String,
    ): String? =
        runCatching {
            client.sql("UPDATE payments.provider_request SET $change WHERE id = :id").param("id", request).update()
        }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val PREVIOUS_VERSION = "2026.12.01.1100"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        val OLD_OPERATIONS = listOf("CREATE_PIX_CHARGE", "START_TERMINAL_OPERATION", "CANCEL_TERMINAL_OPERATION")
        val NEW_OPERATIONS = listOf("START_TERMINAL_AUTHORIZATION", "CANCEL_TERMINAL_AUTHORIZATION")
    }
}
