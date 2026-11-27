package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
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
 * A migração da devolução pela `PaymentsApi` (D3 e D4 da E16 do M7): a cadência `payments.refund_check` (uma por
 * devolução, com FK e os privilégios do papel da aplicação) e, em `payments.confirmation_discrepancy`, os dois tipos de
 * divergência de devolução, que exigem o `refund_id` de uma devolução da mesma intenção (FK composta), únicos por
 * devolução e tipo, sem mudar a regra das linhas antigas (sem `refund_id`, únicas por intenção, tipo e pagamento),
 * aplicados sobre as linhas existentes. A tabela segue *append-only*.
 */
@IntegrationTest
class RefundCheckMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `a refund check belongs to an existing refund, one per refund, and the application role keeps it`() {
        val refund = insertRefund(jdbc, succeededIntent(jdbc, PaymentIntentFixtures.endToEndId()))

        insertCheck(jdbc, refund) shouldBe 1
        jdbc
            .sql("UPDATE payments.refund_check SET next_check_at = now(), checks = checks + 1 WHERE refund_id = :id")
            .param("id", refund)
            .update() shouldBe 1
        jdbc
            .sql("SELECT checks FROM payments.refund_check WHERE refund_id = :id")
            .param("id", refund)
            .query(Int::class.java)
            .single() shouldBe 1
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf { insertCheck(client, UuidV7.generate()) } shouldBe FOREIGN_KEY_VIOLATION
                    sqlStateOf { insertCheck(client, refund) } shouldBe UNIQUE_VIOLATION
                    val other = insertRefund(client, succeededIntent(client, PaymentIntentFixtures.endToEndId()))
                    sqlStateOf { insertCheck(client, other, checks = -1) } shouldBe CHECK_VIOLATION
                }
            }
        }
    }

    @Test
    fun `refund discrepancies apply over existing rows, need a refund of the intent and are one per refund and kind`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_REFUND_DISCREPANCIES))
            val proof = PaymentIntentFixtures.endToEndId()
            val intent = succeededIntent(database, proof)
            val refund = insertRefund(database, intent, "4.00")
            val other = insertRefund(database, intent, "3.00")
            val foreign = insertRefund(database, succeededIntent(database, PaymentIntentFixtures.endToEndId()))
            val existing =
                listOf("AMOUNT_MISMATCH", "PAID_AFTER_FAILURE", "DIFFERENT_END_TO_END_ID").map { kind ->
                    insertDiscrepancy(database, intent, kind, proof, refundId = null)
                }

            migrateTo(MigrationVersion.LATEST)

            database
                .sql("SELECT id FROM payments.confirmation_discrepancy WHERE intent_id = :id AND refund_id IS NULL")
                .param("id", intent)
                .query(UUID::class.java)
                .list() shouldContainExactlyInAnyOrder existing
            val app = appClientOf(database)
            assertSoftly {
                listOf("dono" to database, "aplicação" to app).forEach { (role, client) ->
                    withClue(role) {
                        REFUND_KINDS.forEach { kind ->
                            withClue(kind) {
                                sqlStateOf { insertDiscrepancy(client, intent, kind, proof, refundId = null) } shouldBe
                                    CHECK_VIOLATION
                                sqlStateOf { insertDiscrepancy(client, intent, kind, proof, foreign) } shouldBe
                                    FOREIGN_KEY_VIOLATION
                            }
                        }
                        sqlStateOf { insertDiscrepancy(client, intent, "AMOUNT_MISMATCH", proof, refund) } shouldBe
                            CHECK_VIOLATION
                        sqlStateOf { insertDiscrepancy(client, intent, "AMOUNT_MISMATCH", proof, null) } shouldBe
                            UNIQUE_VIOLATION
                    }
                }
            }
            // Cada devolução tem a sua: a mesma intenção, o mesmo tipo e o mesmo pagamento em duas devoluções.
            REFUND_KINDS.forEach { kind ->
                insertDiscrepancy(app, intent, kind, proof, refund)
                insertDiscrepancy(app, intent, kind, proof, other)
                listOf(database, app).forEach { client ->
                    sqlStateOf { insertDiscrepancy(client, intent, kind, proof, refund) } shouldBe UNIQUE_VIOLATION
                }
            }
            database
                .sql("SELECT count(*) FROM payments.confirmation_discrepancy WHERE refund_id = :refund")
                .param("refund", refund)
                .query(Int::class.java)
                .single() shouldBe REFUND_KINDS.size
        }
    }

    @Test
    fun `confirmation discrepancies stay append-only with the refund column`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.confirmation_discrepancy"
        val proof = PaymentIntentFixtures.endToEndId()
        val intent = succeededIntent(jdbc, proof)
        val refund = insertRefund(jdbc, intent)
        val discrepancy = insertDiscrepancy(jdbc, intent, "REFUNDED_AFTER_FAILURE", proof, refund)

        listOf(
            "UPDATE payments.confirmation_discrepancy SET refund_id = NULL WHERE id = :id",
            "DELETE FROM payments.confirmation_discrepancy WHERE id = :id",
        ).forEach { sql ->
            withClue(sql) {
                sqlStateOf { jdbc.sql(sql).param("id", discrepancy).update() } shouldBe INSUFFICIENT_PRIVILEGE
                sqlStateOf { owner.sql(sql).param("id", discrepancy).update() } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    /** O papel da aplicação no banco temporário de [owner] (o mesmo servidor, outro banco). */
    private fun appClientOf(owner: JdbcClient): JdbcClient {
        val name = owner.sql("SELECT current_database()").query(String::class.java).single()
        val postgres = PostgresContainer.instance
        val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_PORT)}/$name"
        return JdbcClient.create(
            DriverManagerDataSource(url, PostgresContainer.APP_USERNAME, PostgresContainer.appPassword),
        )
    }

    /**
     * Um banco novo no mesmo servidor, migrado em etapas pela configuração da aplicação ([migrateTo] até a versão
     * pedida), para gravar linhas na versão anterior do schema. Removido no fim.
     */
    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "refund_check_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    /** Uma intenção confirmada de um provedor integrado, de 10,00, com o [endToEndId] da prova. */
    private fun succeededIntent(
        client: JdbcClient,
        endToEndId: String,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, end_to_end_id, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'PIX_TEST', 'SUCCEEDED',
                    :reference, now(), now(), :e2e, 0, now() + interval '1 hour')
                """.trimIndent(),
            ).param("id", id)
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("e2e", endToEndId)
            .update()
        return id
    }

    private fun insertRefund(
        client: JdbcClient,
        intent: UUID,
        amount: String = "1.00",
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, CAST(:amount AS numeric), :reference, 'REQUESTED', now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("amount", amount)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun insertCheck(
        client: JdbcClient,
        refund: UUID,
        checks: Int = 0,
    ): Int =
        client
            .sql(
                "INSERT INTO payments.refund_check (refund_id, next_check_at, checks) " +
                    "VALUES (:refund, now(), :checks)",
            ).param("refund", refund)
            .param("checks", checks)
            .update()

    private fun insertDiscrepancy(
        client: JdbcClient,
        intent: UUID,
        kind: String,
        endToEndId: String,
        refundId: UUID?,
    ): UUID {
        val id = UuidV7.generate()
        // Sem a coluna quando não há devolução: as linhas antigas são gravadas antes de a coluna existir.
        val refundColumn = if (refundId == null) "" else ", refund_id"
        val refundValue = if (refundId == null) "" else ", :refund"
        val statement =
            client
                .sql(
                    "INSERT INTO payments.confirmation_discrepancy " +
                        "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at$refundColumn) " +
                        "VALUES (:id, :intent, :kind, 10.00, :e2e, now()$refundValue)",
                ).param("id", id)
                .param("intent", intent)
                .param("kind", kind)
                .param("e2e", endToEndId)
        (if (refundId == null) statement else statement.param("refund", refundId)).update()
        return id
    }

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        /** A última versão antes da cadência e das divergências de devolução (V2026_11_24_1200). */
        const val BEFORE_REFUND_DISCREPANCIES = "2026.11.24.1100"
        val REFUND_KINDS = listOf("REFUNDED_AFTER_FAILURE", "NOT_DONE_AFTER_SUCCESS")
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
