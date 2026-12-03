package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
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
 * A migração da conciliação (D7 da E05 do M7): só aditiva, sobre banco com dados (o que já existe segue igual, e a
 * `api` anterior, que não conhece as tabelas novas, segue lendo e gravando), e as três tabelas novas são *append-only*
 * para o dono e para o papel da aplicação, com os `CHECK`s de formato, coerência e chave única da resolução.
 */
@IntegrationTest
class ReconciliationMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the migration only adds tables and leaves the existing rows and columns untouched`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val intent = insertIntent(database)
            val before = snapshot(database)
            val columnsBefore = columns(database)

            // Só até a migração da E05: as posteriores (como a da E29) têm as suas tabelas e testes.
            migrateTo(MigrationVersion.fromVersion(RECONCILIATION_VERSION))

            snapshot(database) shouldBe before
            columns(database) shouldBe columnsBefore
            // A api anterior segue gravando: nenhuma coluna ou restrição nova nas tabelas que ela conhece.
            insertIntent(database)
            database
                .sql("SELECT count(*) FROM payments.payment_intent WHERE id = :id")
                .param("id", intent)
                .query(Long::class.java)
                .single() shouldBe 1L
            database
                .sql(
                    "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'payments' " +
                        "AND table_name LIKE 'reconciliation_%'",
                ).query(Long::class.java)
                .single() shouldBe TABLES.size.toLong()
        }
    }

    @Test
    fun `the three tables are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContainAll TABLES.map { "payments.$it" }
        val run = insertRun(owner)
        val item = insertItem(owner, run)
        val resolution = insertResolution(owner, item, "v1:PAYMENT_WITHOUT_TRANSACTION:$item")
        val statements =
            mapOf(
                "reconciliation_run" to run,
                "reconciliation_item" to item,
                "reconciliation_resolution" to resolution,
            )

        statements.forEach { (table, id) ->
            listOf(
                "UPDATE payments.$table SET id = id WHERE id = '$id'",
                "DELETE FROM payments.$table WHERE id = '$id'",
            ).forEach { sql ->
                withClue("aplicação: $sql") { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
                withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
            }
        }
    }

    @Test
    fun `the item checks refuse incoherent results and malformed references`() {
        val run = insertRun(owner)
        val intent = insertIntent(owner)
        val rejected =
            mapOf(
                "MATCHED with a divergence key" to
                    { c: JdbcClient -> insertItem(c, run, result = "MATCHED", key = "v1:X:1") },
                "divergence with no key" to { c: JdbcClient ->
                    insertItem(c, run, result = "PAYMENT_WITHOUT_TRANSACTION", key = null)
                },
                "unknown result" to { c: JdbcClient -> insertItem(c, run, result = "OTHER") },
                "MATCHED with another amount" to { c: JdbcClient ->
                    insertItem(c, run, result = "MATCHED", key = null, providerAmount = "11.00")
                },
                "AMOUNT_MISMATCH with the same amount" to { c: JdbcClient ->
                    insertItem(c, run, result = "AMOUNT_MISMATCH", key = "v1:A:1")
                },
                "payment without transaction with the provider side" to { c: JdbcClient ->
                    insertItem(c, run, result = "PAYMENT_WITHOUT_TRANSACTION", key = "v1:P:1", providerAmount = "10.00")
                },
                "Pix reference out of format" to { c: JdbcClient ->
                    insertItem(c, run, result = "MATCHED", key = null, reference = "E123")
                },
                "card reference in lower case" to { c: JdbcClient ->
                    insertItem(c, run, result = "MATCHED", key = null, kind = "CARD", reference = "abc123")
                },
                "TEF item with no card transaction" to { c: JdbcClient ->
                    insertItem(
                        c,
                        run,
                        result = "TEF_UNVERIFIED_UNMATCHED",
                        key = "v1:T:1",
                        kind = "CARD",
                        providerAmount = null,
                    )
                },
                "unknown intent" to { c: JdbcClient -> insertItem(c, run, intent = UuidV7.generate()) },
            )

        roles.forEach { (role, client) ->
            rejected.forEach { (name, statement) ->
                withClue("$role: $name") {
                    sqlStateOf { statement(client) } shouldBe
                        if (name == "unknown intent") FOREIGN_KEY_VIOLATION else CHECK_VIOLATION
                }
            }
        }
        check(intent != run)
    }

    @Test
    fun `a divergence key is resolved at most once, by both roles`() {
        val run = insertRun(owner)
        val item = insertItem(owner, run)
        val other = insertItem(owner, run)
        insertResolution(owner, item, "v1:PAYMENT_WITHOUT_TRANSACTION:shared")

        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertResolution(client, other, "v1:PAYMENT_WITHOUT_TRANSACTION:shared") } shouldBe
                    UNIQUE_VIOLATION
                sqlStateOf {
                    insertResolution(
                        client,
                        other,
                        "v1:PAYMENT_WITHOUT_TRANSACTION:x",
                        reason = "ab",
                    )
                } shouldBe
                    CHECK_VIOLATION
                sqlStateOf { insertResolution(client, UuidV7.generate(), "v1:PAYMENT_WITHOUT_TRANSACTION:y") } shouldBe
                    FOREIGN_KEY_VIOLATION
            }
        }
    }

    private fun snapshot(client: JdbcClient): List<String?> =
        client
            .sql("SELECT id::text || '|' || status || '|' || amount FROM payments.payment_intent ORDER BY id")
            .query(String::class.java)
            .list()

    private fun columns(client: JdbcClient): List<String?> =
        client
            .sql(
                "SELECT table_name || '.' || column_name || ':' || data_type FROM information_schema.columns " +
                    "WHERE table_schema = 'payments' AND table_name NOT LIKE 'reconciliation_%' " +
                    "ORDER BY table_name, column_name",
            ).query(String::class.java)
            .list()

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_reconciliation_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private fun insertRun(client: JdbcClient): UUID {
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

    /**
     * Um item de [run]; o padrão é o `MATCHED` de um Pix (a referência é a de um endToEndId, 10,00 nos dois lados). A
     * intenção é criada se não vier uma.
     */
    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun insertItem(
        client: JdbcClient,
        run: UUID,
        result: String = "PAYMENT_WITHOUT_TRANSACTION",
        key: String? = "v1:PAYMENT_WITHOUT_TRANSACTION:${UuidV7.generate()}",
        kind: String = "PIX",
        reference: String? = null,
        providerAmount: String? = "unset",
        intent: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        val providerSide =
            providerAmount != "unset" ||
                (result != "PAYMENT_WITHOUT_TRANSACTION" && result != "TEF_UNVERIFIED_UNMATCHED")
        val amount = if (providerAmount == "unset") "10.00" else providerAmount
        client
            .sql(
                """
                INSERT INTO payments.reconciliation_item (id, run_id, result, divergence_key, intent_id,
                    transaction_kind, provider_reference, provider_amount, provider_occurred_at, recorded_amount,
                    recorded_at)
                VALUES (:id, :run, :result, :key, :intent, :kind, :reference, CAST(:providerAmount AS numeric),
                    CASE WHEN CAST(:providerAmount AS numeric) IS NULL THEN NULL ELSE now() END,
                    10.00, now())
                """.trimIndent(),
            ).param("id", id)
            .param("run", run)
            .param("result", result)
            .param("key", key)
            .param("intent", intent ?: insertIntent(owner))
            .param("kind", kind)
            .param("reference", if (providerSide) (reference ?: E2E) else null)
            .param("providerAmount", if (providerSide) amount else null)
            .update()
        return id
    }

    private fun insertResolution(
        client: JdbcClient,
        item: UUID,
        key: String,
        reason: String = "Conferido com o extrato.",
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.reconciliation_resolution (id, divergence_key, item_id, reason, resolved_by,
                    resolved_at)
                VALUES (:id, :key, :item, :reason, gen_random_uuid(), now())
                """.trimIndent(),
            ).param("id", id)
            .param("key", key)
            .param("item", item)
            .param("reason", reason)
            .update()
        return id
    }

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val PREVIOUS_VERSION = "2026.12.01.1500"
        const val RECONCILIATION_VERSION = "2026.12.03.1000"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val E2E = "E12345678202612011005abcdefghijk"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        val TABLES = listOf("reconciliation_run", "reconciliation_item", "reconciliation_resolution")
    }
}
