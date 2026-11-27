package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * As migrações `V2026_11_27_1400` e `V2026_11_27_1500` da E18 do M7 sobre linhas que já existiam (Riscos: migração
 * sobre dados): as transações TEF (aprovada, divergente e recusada) gravadas antes da 1400 seguem as mesmas, sem
 * nenhuma reescrita (mesmo `xmin` e mesmo conteúdo), e as operações de terminal gravadas antes da 1500 também.
 */
@IntegrationTest
class SmartPosMigrationOverExistingRowsTest(
    @Autowired private val flyway: Flyway,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    @Test
    fun `existing TEF transactions and terminal operations are not rewritten by the Smart POS migrations`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_SMART_POS_CARD))
            val approved = tef(database, "APPROVED", "RECORDED", nsu = "NSUAPPROVED000001")
            val diverging = tef(database, "APPROVED", "DISCREPANCY", nsu = "NSUDIVERGING00001")
            val declined = tef(database, "DECLINED", "DECLINED", nsu = null)
            val before = snapshot(database)
            before.keys shouldContainExactlyInAnyOrder listOf(approved, diverging, declined)

            migrateTo(MigrationVersion.fromVersion(SMART_POS_CARD))

            snapshot(database) shouldBe before
            // As linhas antigas valem para as regras novas: continuam TEF do cliente, sem id de pagamento.
            database
                .sql(
                    "SELECT count(*) FROM payments.card_transaction WHERE mode = 'TEF' AND source = 'CLIENT_REPORT' " +
                        "AND provider_payment_id IS NULL",
                ).query(Int::class.java)
                .single() shouldBe 3

            val operation = terminalOperation(database, "MISMATCH")
            val operationBefore = operationSnapshot(database)

            migrateTo(MigrationVersion.LATEST)

            snapshot(database) shouldBe before
            operationSnapshot(database) shouldBe operationBefore
            operationBefore.keys shouldBe setOf(operation)
        }
    }

    /** O `xmin` e as colunas antigas de cada linha (a coluna nova fica de fora): uma linha reescrita muda de `xmin`. */
    private fun snapshot(client: JdbcClient): Map<UUID, String> =
        client
            .sql(
                "SELECT id, xmin::text || '|' || CAST((id, intent_id, mode, kind, source, terminal_id, nsu, amount, " +
                    "result, outcome, reported_at) AS text) FROM payments.card_transaction",
            ).query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()
            .toMap()

    private fun operationSnapshot(client: JdbcClient): Map<UUID, String> =
        client
            .sql("SELECT intent_id, xmin::text || '|' || CAST(t AS text) FROM payments.terminal_operation t")
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()
            .toMap()

    private fun intent(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'PENDING',
                    now(), 0, now() + interval '15 minutes')
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    private fun tef(
        client: JdbcClient,
        result: String,
        outcome: String,
        nsu: String?,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, nsu, amount,
                    result, outcome, reported_at)
                VALUES (:id, :intent, 'TEF', 'SALE', 'CLIENT_REPORT', 'T1', :nsu, 10.00, :result, :outcome, now())
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent(client))
            .param("nsu", nsu)
            .param("result", result)
            .param("outcome", outcome)
            .update()
        return id
    }

    private fun terminalOperation(
        client: JdbcClient,
        held: String,
    ): UUID {
        val intent = intent(client)
        client
            .sql(
                """
                INSERT INTO payments.terminal_operation (intent_id, terminal_alias, terminal_ref, next_check_at,
                    checks, last_state, last_final, held_reason, created_at)
                VALUES (:intent, 'POS-1', 'PAX_A910', now(), 2, 'PENDING', false, :held, now())
                """.trimIndent(),
            ).param("intent", intent)
            .param("held", held)
            .update()
        return intent
    }

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "smart_pos_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private companion object {
        const val BEFORE_SMART_POS_CARD = "2026.11.27.1300"
        const val SMART_POS_CARD = "2026.11.27.1400"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
    }
}
