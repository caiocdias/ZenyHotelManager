package com.zeny.hotel.payments

import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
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
 * A migração do estorno TEF (E25 do M7): `payments.tef_refund` (uma por devolução, com FK e privilégios do papel da
 * aplicação) é *append-only* (nem o dono muda ou apaga), e a migração se aplica sobre um banco com linhas existentes.
 */
@IntegrationTest
class TefRefundMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    @Test
    fun `a TEF refund belongs to an existing refund, one per refund, for both roles`() {
        listOf("dono" to owner, "aplicação" to jdbc).forEach { (role, client) ->
            withClue(role) {
                val refund = insertRefund(client, insertIntent(client))
                insertTefRefund(client, refund) shouldBe 1
                sqlStateOf { insertTefRefund(client, refund) } shouldBe UNIQUE_VIOLATION
                sqlStateOf { insertTefRefund(client, UuidV7.generate()) } shouldBe FOREIGN_KEY_VIOLATION
            }
        }
    }

    @Test
    fun `TEF refunds are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.tef_refund"
        val refund = insertRefund(jdbc, insertIntent(jdbc))
        insertTefRefund(jdbc, refund)
        val statements =
            listOf(
                "UPDATE payments.tef_refund SET expires_at = now() WHERE refund_id = '$refund'",
                "DELETE FROM payments.tef_refund WHERE refund_id = '$refund'",
            )

        statements.forEach { sql ->
            withClue(sql) { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
            withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
        }
        sqlStateOf { jdbc.sql("TRUNCATE payments.tef_refund").update() } shouldBe INSUFFICIENT_PRIVILEGE
    }

    @Test
    fun `the migration applies over a database with existing intents and refunds`() {
        val name = "tef_refund_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
        owner.sql("CREATE DATABASE $name").update()
        try {
            val postgres = PostgresContainer.instance
            val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_PORT)}/$name"
            val dataSource =
                DriverManagerDataSource(url, PostgresContainer.ownerUsername, PostgresContainer.ownerPassword)

            fun migrateTo(version: MigrationVersion) {
                Flyway
                    .configure()
                    .configuration(flyway.configuration)
                    .dataSource(dataSource)
                    .target(version)
                    .load()
                    .migrate()
            }
            val database = JdbcClient.create(dataSource)
            migrateTo(MigrationVersion.fromVersion(BEFORE_TEF_REFUND))
            val refund = insertRefund(database, insertIntent(database))

            migrateTo(MigrationVersion.LATEST)

            insertTefRefund(database, refund) shouldBe 1
            database
                .sql("SELECT count(*) FROM payments.refund WHERE id = :id")
                .param("id", refund)
                .query(Int::class.java)
                .single() shouldBe 1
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
                    created_at, succeeded_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'SUCCEEDED', now(),
                    now(), 0, now() + interval '1 hour')
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    private fun insertRefund(
        client: JdbcClient,
        intent: UUID,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, 10.00, :reference, 'REQUESTED', now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param(
                "reference",
                com.zeny.hotel.payments.domain.PaymentIdentifiers
                    .newServerReference(),
            ).update()
        return id
    }

    private fun insertTefRefund(
        client: JdbcClient,
        refund: UUID,
    ): Int =
        client
            .sql(
                "INSERT INTO payments.tef_refund (refund_id, expires_at, created_at) " +
                    "VALUES (:refund, now() + interval '15 minutes', now())",
            ).param("refund", refund)
            .update()

    private fun sqlStateOf(statement: () -> Unit): String? =
        shouldThrow<DataAccessException> { statement() }.let { e ->
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val BEFORE_TEF_REFUND = "2026.11.30.1100"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val RESTRICT_VIOLATION = "23001"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
    }
}
