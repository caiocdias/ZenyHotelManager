package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.Types
import java.util.UUID

/**
 * A migração `V2026_11_29_1300` da E19 do M7 (a captura da pré-autorização) sobre linhas que já existiam: as intenções
 * e as transações de cartão gravadas antes seguem as mesmas, sem reescrita (mesmo `xmin` e mesmo conteúdo), com
 * `card_authorization_id` nulo; o `CHECK` do tipo aceita `CAPTURE`; a coluna nova aponta para uma pré-autorização que
 * existe e é fixa como as outras colunas fixas da intenção; uma só captura em curso ou feita por pré-autorização.
 */
@IntegrationTest
class CardCaptureMigrationTest(
    @Autowired private val flyway: Flyway,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    @Test
    fun `existing intents and card transactions are not rewritten and the new rules hold`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_CAPTURE))
            val pending = intent(database, "TEF")
            sale(database, intent(database, "TEF"), "NSUOLD00001")
            intent(database, "MANUAL")
            val authorization = authorization(database)
            val intentsBefore = intents(database)
            val transactionsBefore = transactions(database)

            migrateTo(MigrationVersion.LATEST)

            intents(database) shouldBe intentsBefore
            transactions(database) shouldBe transactionsBefore
            database
                .sql("SELECT count(*) FROM payments.payment_intent WHERE card_authorization_id IS NOT NULL")
                .query(Int::class.java)
                .single() shouldBe 0

            val capture = intent(database, "TEF", authorization)
            sale(database, capture, "NSUCAPTURE01", kind = "CAPTURE")
            shouldThrow<DataAccessException> { sale(database, capture, "NSUREFUND01", kind = "REFUND") }
                .message shouldContain "card_transaction_kind_ck"
            // Uma captura em curso (ou feita) por pré-autorização, também para quem escreve direto no banco.
            shouldThrow<DataAccessException> { intent(database, "TEF", authorization) }
                .message shouldContain "payment_intent_card_capture_open_uk"
            intent(database, "TEF", authorization(database))
            shouldThrow<DataAccessException> { intent(database, "TEF", UuidV7.generate()) }
                .message shouldContain "payment_intent_card_authorization_fk"
            val changes = listOf(pending to authorization, capture to null, capture to authorization(database))
            changes.forEach { (id, value) ->
                shouldThrow<DataAccessException> {
                    database
                        .sql("UPDATE payments.payment_intent SET card_authorization_id = :value WHERE id = :id")
                        .param("value", value, Types.OTHER)
                        .param("id", id)
                        .update()
                }.message shouldContain "Coluna fixa"
            }
        }
    }

    /** O `xmin` e as colunas antigas de cada intenção: uma linha reescrita muda de `xmin`. */
    private fun intents(client: JdbcClient): Map<UUID, String> =
        client
            .sql(
                "SELECT id, xmin::text || '|' || CAST((id, purpose, target_type, target_id, amount, provider, " +
                    "status, created_at, expires_at, version) AS text) FROM payments.payment_intent",
            ).query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()
            .toMap()

    private fun transactions(client: JdbcClient): Map<UUID, String> =
        client
            .sql("SELECT id, xmin::text || '|' || CAST(t AS text) FROM payments.card_transaction t")
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .list()
            .toMap()

    private fun intent(
        client: JdbcClient,
        provider: String,
        authorization: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        val columns = if (authorization == null) "" else ", card_authorization_id"
        val values = if (authorization == null) "" else ", :authorization"
        val expiry = if (provider == "MANUAL") "NULL" else "now() + interval '15 minutes'"
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, version, expires_at$columns)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, :provider, 'PENDING',
                    now(), 0, $expiry$values)
                """.trimIndent(),
            ).param("id", id)
            .param("provider", provider)
            .apply { if (authorization != null) param("authorization", authorization) }
            .update()
        return id
    }

    private fun sale(
        client: JdbcClient,
        intent: UUID,
        nsu: String,
        kind: String = "SALE",
    ) {
        client
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, nsu, amount,
                    result, outcome, reported_at)
                VALUES (:id, :intent, 'TEF', :kind, 'CLIENT_REPORT', 'T1', :nsu, 10.00, 'APPROVED', 'RECORDED', now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("intent", intent)
            .param("kind", kind)
            .param("nsu", nsu)
            .update()
    }

    private fun authorization(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, nsu, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 500.00, 'TEF', 'AUTHORIZED',
                    now() + interval '15 minutes', now() + interval '7 days', 'T1', :nsu, now(), now(), 1)
                """.trimIndent(),
            ).param("id", id)
            .param("nsu", "NSU${id.toString().takeLast(SUFFIX).replace("-", "").uppercase()}")
            .update()
        return id
    }

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "card_capture_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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
        const val BEFORE_CAPTURE = "2026.11.29.1200"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
    }
}
