package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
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
 * A migração das divergências de cartão (D3 da E03 do M7): em `payments.confirmation_discrepancy` o tipo novo
 * `CARD_APPROVED_AFTER_FINAL` exige o `card_transaction_id` de uma transação da mesma intenção (FK composta), aceita o
 * `endToEndId` nulo e é único por transação; os tipos antigos seguem como eram (exigem o `endToEndId`, nunca levam a
 * transação), aplicado sobre as linhas existentes. A tabela segue *append-only* e a lista de tipos do banco é a do
 * Kotlin.
 */
@IntegrationTest
class CardDiscrepancyMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    @Test
    fun `the card kind applies over existing rows, which keep their rules`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_CARD_DISCREPANCIES))
            val proof = PaymentIntentFixtures.endToEndId()
            val intent = intent(database)
            val existing =
                listOf("AMOUNT_MISMATCH", "PAID_AFTER_FAILURE", "DIFFERENT_END_TO_END_ID").map { kind ->
                    discrepancy(database, intent, kind, proof)
                }

            migrateTo(MigrationVersion.LATEST)

            database
                .sql("SELECT id FROM payments.confirmation_discrepancy WHERE intent_id = :id")
                .param("id", intent)
                .query(UUID::class.java)
                .list() shouldContainExactlyInAnyOrder existing
            val transaction = transaction(database, intent)
            val app = appClientOf(database)
            assertSoftly {
                listOf("dono" to database, "aplicação" to app).forEach { (role, client) ->
                    withClue(role) {
                        // Os antigos: o endToEndId segue obrigatório, a transação de cartão é proibida, e a regra de
                        // uma por intenção, tipo e pagamento segue de pé.
                        sqlStateOf { discrepancy(client, intent, "AMOUNT_MISMATCH", null) } shouldBe CHECK_VIOLATION
                        sqlStateOf { discrepancy(client, intent, "AMOUNT_MISMATCH", proof, transaction) } shouldBe
                            CHECK_VIOLATION
                        sqlStateOf { discrepancy(client, intent, "AMOUNT_MISMATCH", proof) } shouldBe UNIQUE_VIOLATION
                    }
                }
            }
        }
    }

    @Test
    fun `the card kind needs a transaction of the same intent, takes no end to end id and is one per transaction`() {
        val intent = intent(jdbc)
        val other = intent(jdbc)
        val transaction = transaction(jdbc, intent)
        val foreign = transaction(jdbc, other)

        assertSoftly {
            listOf("dono" to owner, "aplicação" to jdbc).forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf { discrepancy(client, intent, CARD_KIND, null, null) } shouldBe CHECK_VIOLATION
                    sqlStateOf { discrepancy(client, intent, CARD_KIND, null, foreign) } shouldBe FOREIGN_KEY_VIOLATION
                    sqlStateOf { discrepancy(client, intent, CARD_KIND, null, UuidV7.generate()) } shouldBe
                        FOREIGN_KEY_VIOLATION
                }
            }
        }
        discrepancy(jdbc, intent, CARD_KIND, null, transaction)
        assertSoftly {
            listOf("dono" to owner, "aplicação" to jdbc).forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf { discrepancy(client, intent, CARD_KIND, null, transaction) } shouldBe UNIQUE_VIOLATION
                }
            }
        }
        // Outra transação da mesma intenção tem a sua divergência.
        discrepancy(jdbc, intent, CARD_KIND, null, transaction(jdbc, intent))
        jdbc
            .sql("SELECT count(*) FROM payments.confirmation_discrepancy WHERE intent_id = :id")
            .param("id", intent)
            .query(Int::class.java)
            .single() shouldBe 2
    }

    @Test
    fun `the card kind never takes a refund`() {
        val intent = succeededPixIntent(jdbc)
        val transaction = transaction(jdbc, intent)
        val refund = refundOf(jdbc, intent)

        sqlStateOf { discrepancy(jdbc, intent, CARD_KIND, null, transaction, refund) } shouldBe CHECK_VIOLATION
    }

    @Test
    fun `the kinds in the database are the ones in Kotlin`() {
        val definition =
            jdbc
                .sql(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                        "WHERE conname = 'confirmation_discrepancy_kind_ck'",
                ).query(String::class.java)
                .single()

        Regex("'([A-Z_]+)'").findAll(definition).map { it.groupValues[1] }.toList() shouldContainExactlyInAnyOrder
            ConfirmationDiscrepancyKind.entries.map { it.name }
        ConfirmationDiscrepancyKind.CARD_APPROVED_AFTER_FINAL.name shouldBe CARD_KIND
    }

    @Test
    fun `confirmation discrepancies stay append-only with the card column`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.confirmation_discrepancy"
        val intent = intent(jdbc)
        val row = discrepancy(jdbc, intent, CARD_KIND, null, transaction(jdbc, intent))

        listOf(
            "UPDATE payments.confirmation_discrepancy SET card_transaction_id = NULL WHERE id = :id",
            "DELETE FROM payments.confirmation_discrepancy WHERE id = :id",
        ).forEach { sql ->
            withClue(sql) {
                sqlStateOf { jdbc.sql(sql).param("id", row).update() } shouldBe INSUFFICIENT_PRIVILEGE
                sqlStateOf { owner.sql(sql).param("id", row).update() } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    private fun appClientOf(owner: JdbcClient): JdbcClient {
        val name = owner.sql("SELECT current_database()").query(String::class.java).single()
        val postgres = PostgresContainer.instance
        val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(POSTGRES_PORT)}/$name"
        return JdbcClient.create(
            DriverManagerDataSource(url, PostgresContainer.APP_USERNAME, PostgresContainer.appPassword),
        )
    }

    /** Um banco novo no mesmo servidor, migrado em etapas pela configuração da aplicação; removido no fim. */
    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "card_discrepancy_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    /** Uma intenção TEF pendente, de 10,00. */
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

    /** Uma intenção Pix confirmada de 10,00 (a devolução só existe para uma confirmada). */
    private fun succeededPixIntent(client: JdbcClient): UUID {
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
            .param("e2e", PaymentIntentFixtures.endToEndId())
            .update()
        return id
    }

    /** Uma transação aprovada e divergente da [intent], com NSU próprio. */
    private fun transaction(
        client: JdbcClient,
        intent: UUID,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, nsu, amount,
                    result, outcome, reported_at)
                VALUES (:id, :intent, 'TEF', 'SALE', 'CLIENT_REPORT', 'T1', :nsu, 10.00, 'APPROVED', 'DISCREPANCY',
                    now())
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("nsu", (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString(""))
            .update()
        return id
    }

    private fun refundOf(
        client: JdbcClient,
        intent: UUID,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, 1.00, :reference, 'REQUESTED', now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    /** Uma divergência; as colunas de cartão e de devolução só entram no `INSERT` quando dadas (versões antigas). */
    @Suppress("LongParameterList") // uma coluna por parâmetro
    private fun discrepancy(
        client: JdbcClient,
        intent: UUID,
        kind: String,
        endToEndId: String?,
        cardTransaction: UUID? = null,
        refund: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        val columns = listOfNotNull(cardTransaction?.let { "card_transaction_id" }, refund?.let { "refund_id" })
        val values = listOfNotNull(cardTransaction?.let { ":card" }, refund?.let { ":refund" })
        var statement =
            client
                .sql(
                    "INSERT INTO payments.confirmation_discrepancy " +
                        "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at" +
                        columns.joinToString("") { ", $it" } +
                        ") VALUES (:id, :intent, :kind, 10.00, :e2e, now()" +
                        values.joinToString("") { ", $it" } + ")",
                ).param("id", id)
                .param("intent", intent)
                .param("kind", kind)
                .param("e2e", endToEndId)
        if (cardTransaction != null) statement = statement.param("card", cardTransaction)
        if (refund != null) statement = statement.param("refund", refund)
        statement.update()
        return id
    }

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        /** A última versão antes das divergências de cartão (V2026_11_27_1100). */
        const val BEFORE_CARD_DISCREPANCIES = "2026.11.27.1000"
        const val CARD_KIND = "CARD_APPROVED_AFTER_FINAL"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val NSU_LENGTH = 16
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
