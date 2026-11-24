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
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID

/**
 * A migração do ciclo de vida da intenção, das devoluções e das divergências (E01 do M7) sobre a tabela com dados: as
 * intenções anteriores (pendentes, confirmadas, recusadas com motivo em texto e as do `MANUAL` com referência repetida)
 * atravessam a migração intactas, e depois dela o banco recusa, tanto ao dono quanto ao papel da aplicação, a
 * transição fora do D1, a mudança de coluna fixa da intenção e da devolução, a transição inválida da devolução e a soma
 * de devoluções acima do confirmado. As divergências são *append-only*.
 */
@IntegrationTest
class PaymentsMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the migration applies over existing intents and keeps legacy failure text and repeated manual references`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val pending = legacyIntent(database, "PENDING", "PIX_LEGACY", "txidlegacy")
            val manualOne = legacyIntent(database, "SUCCEEDED", "MANUAL", "AUT123")
            val manualTwo = legacyIntent(database, "SUCCEEDED", "MANUAL", "AUT123")
            val failed = legacyIntent(database, "FAILED", "MANUAL", null, failureReason = "Saldo insuficiente")

            migrateTo(MigrationVersion.LATEST)

            database
                .sql("SELECT id, status, failure_reason FROM payments.payment_intent")
                .query { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getString(2), rs.getString(3)) }
                .list() shouldContainExactlyInAnyOrder
                listOf(
                    Triple(pending, "PENDING", null),
                    Triple(manualOne, "SUCCEEDED", null),
                    Triple(manualTwo, "SUCCEEDED", null),
                    Triple(failed, "FAILED", "Saldo insuficiente"),
                )
            database
                .sql(
                    "SELECT convalidated FROM pg_constraint WHERE conname = 'payment_intent_failure_code_ck' " +
                        "AND conrelid = 'payments.payment_intent'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe false

            // Depois da migração: o MANUAL ainda repete referência; um provedor integrado não; falha só com código.
            insertIntent(database, status = "SUCCEEDED", provider = "MANUAL", reference = "AUT123")
            sqlStateOf { insertIntent(database, provider = "PIX_LEGACY", reference = "txidlegacy") } shouldBe
                UNIQUE_VIOLATION
            sqlStateOf {
                insertIntent(database, status = "FAILED", provider = "MANUAL", failureReason = "Saldo insuficiente")
            } shouldBe CHECK_VIOLATION
            insertIntent(database, status = "FAILED", provider = "MANUAL", failureReason = "PROVIDER_REJECTED")
            database
                .sql("UPDATE payments.payment_intent SET status = 'EXPIRED', expired_at = now() WHERE id = :id")
                .param("id", pending)
                .let { statement -> sqlStateOf { statement.update() } } shouldBe CHECK_VIOLATION
        }
    }

    @Test
    fun `the database refuses a transition out of D1 and a change to a fixed column of the intent`() {
        val pending = insertIntent(owner, expiresAt = "now() + interval '1 hour'")
        val expired = insertIntent(owner, expiresAt = "now() + interval '1 hour'")
        owner
            .sql("UPDATE payments.payment_intent SET status = 'EXPIRED', expired_at = expires_at WHERE id = :id")
            .param("id", expired)
            .update() shouldBe 1
        val succeeded = insertIntent(owner, status = "SUCCEEDED", provider = "MANUAL", reference = "AUT9")

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "amount = amount + 1",
                        "purpose = 'other.purpose'",
                        "target_id = gen_random_uuid()",
                        "provider = 'OTHER_PSP'",
                        "created_at = created_at - interval '1 day'",
                        "expires_at = expires_at + interval '1 day'",
                    ).forEach { change ->
                        withClue(change) { update(client, pending, change) shouldBe RESTRICT_VIOLATION }
                    }
                    update(client, pending, "status = 'EXPIRED', expired_at = now()") shouldBe CHECK_VIOLATION
                    update(client, pending, "status = 'SUCCEEDED', succeeded_at = now(), end_to_end_id = 'E1'")
                        .shouldBe(CHECK_VIOLATION)
                    update(client, expired, "status = 'PENDING', expired_at = NULL") shouldBe RESTRICT_VIOLATION
                    update(client, expired, "status = 'SUCCEEDED', expired_at = NULL, succeeded_at = now()")
                        .shouldBe(RESTRICT_VIOLATION)
                    update(
                        client,
                        succeeded,
                        "status = 'FAILED', succeeded_at = NULL, failed_at = now(), failure_reason = 'X'",
                    ).shouldBe(RESTRICT_VIOLATION)
                    sqlStateOf {
                        client.sql("DELETE FROM payments.payment_intent WHERE id = :id").param("id", pending).update()
                    } shouldBe RESTRICT_VIOLATION
                }
            }
        }
        sqlStateOf { insertIntent(owner, provider = "MANUAL", expiresAt = "now() + interval '1 hour'") } shouldBe
            CHECK_VIOLATION
    }

    @Test
    fun `the database keeps refunds coherent - fixed columns, transitions and never above the confirmed amount`() {
        val intent = insertIntent(owner, status = "SUCCEEDED", provider = "MANUAL", amount = "100.00")
        val first = insertRefund(owner, intent, "60.00")

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf { insertRefund(client, intent, "40.01") } shouldBe CHECK_VIOLATION
                    sqlStateOf { insertRefund(client, intent, "10.00", status = "SUCCEEDED") } shouldBe CHECK_VIOLATION
                    listOf(
                        "amount = 1",
                        "intent_id = gen_random_uuid()",
                        "reference = 'abcdefghijklmnopqrstuvwxyzabcdef'",
                        "requested_at = now() - interval '1 day'",
                    ).forEach { change ->
                        withClue(change) { updateRefund(client, first, change) shouldBe RESTRICT_VIOLATION }
                    }
                    updateRefund(client, first, "status = 'REQUESTED', version = version + 1") shouldBe
                        RESTRICT_VIOLATION
                    sqlStateOf {
                        client.sql("DELETE FROM payments.refund WHERE id = :id").param("id", first).update()
                    } shouldBe RESTRICT_VIOLATION
                }
            }
        }

        jdbc
            .sql("UPDATE payments.refund SET status = 'SUCCEEDED', succeeded_at = now() WHERE id = :id")
            .param("id", first)
            .update() shouldBe 1
        roles.forEach { (role, client) ->
            withClue(role) {
                updateRefund(client, first, "status = 'FAILED', succeeded_at = NULL, failed_at = now()") shouldBe
                    RESTRICT_VIOLATION
            }
        }
        val second = insertRefund(jdbc, intent, "40.00")
        jdbc
            .sql(
                "UPDATE payments.refund SET status = 'FAILED', failed_at = now(), failure_code = 'PROVIDER_REJECTED' " +
                    "WHERE id = :id",
            ).param("id", second)
            .update() shouldBe 1
        insertRefund(jdbc, intent, "40.00")

        val pending = insertIntent(owner)
        sqlStateOf { insertRefund(jdbc, pending, "1.00") } shouldBe CHECK_VIOLATION
    }

    @Test
    fun `confirmation discrepancies are append-only`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.confirmation_discrepancy"
        val intent = insertIntent(owner)
        val discrepancy = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO payments.confirmation_discrepancy " +
                    "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at) " +
                    "VALUES (:id, :intent, 'AMOUNT_MISMATCH', 9.99, :e2e, now())",
            ).param("id", discrepancy)
            .param("intent", intent)
            .param("e2e", PaymentIntentFixtures.endToEndId())
            .update() shouldBe 1

        listOf(
            "UPDATE payments.confirmation_discrepancy SET observed_amount = 1 WHERE id = :id",
            "DELETE FROM payments.confirmation_discrepancy WHERE id = :id",
        ).forEach { sql ->
            withClue(sql) {
                sqlStateOf { jdbc.sql(sql).param("id", discrepancy).update() } shouldBe INSUFFICIENT_PRIVILEGE
                sqlStateOf { owner.sql(sql).param("id", discrepancy).update() } shouldBe RESTRICT_VIOLATION
            }
        }
        sqlStateOf {
            jdbc
                .sql(
                    "INSERT INTO payments.confirmation_discrepancy " +
                        "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at) " +
                        "VALUES (:id, :intent, 'SOMETHING_ELSE', 9.99, :e2e, now())",
                ).param("id", UuidV7.generate())
                .param("intent", intent)
                .param("e2e", PaymentIntentFixtures.endToEndId())
                .update()
        } shouldBe CHECK_VIOLATION
    }

    @Test
    fun `the unique end-to-end id applies over existing intents and the duplicate becomes a discrepancy kind`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_HARDENING))
            val proof = PaymentIntentFixtures.endToEndId()
            val confirmed = succeededIntent(database, proof)
            val other = succeededIntent(database, PaymentIntentFixtures.endToEndId())
            val manual = insertIntent(database, status = "SUCCEEDED", provider = "MANUAL", reference = "AUT9")

            migrateTo(MigrationVersion.LATEST)

            database
                .sql("SELECT id FROM payments.payment_intent")
                .query(UUID::class.java)
                .list() shouldContainExactlyInAnyOrder listOf(confirmed, other, manual)
            sqlStateOf { succeededIntent(database, proof) } shouldBe UNIQUE_VIOLATION
            insertIntent(database, status = "SUCCEEDED", provider = "MANUAL", reference = "AUT9")

            fun duplicate(): Int =
                database
                    .sql(
                        "INSERT INTO payments.confirmation_discrepancy " +
                            "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at) " +
                            "VALUES (:id, :intent, 'DUPLICATE_END_TO_END_ID', 10.00, :e2e, now())",
                    ).param("id", UuidV7.generate())
                    .param("intent", other)
                    .param("e2e", proof)
                    .update()
            duplicate() shouldBe 1
            // A mesma observação de novo: uma divergência por intenção, tipo e pagamento, de qualquer tipo.
            sqlStateOf { duplicate() } shouldBe UNIQUE_VIOLATION
        }
    }

    @Test
    fun `the discrepancy indexes apply over existing rows and refuse repeats for owner and application`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(BEFORE_PAID_AFTER_EXPIRY_INDEX))
            val held = insertIntent(database)
            val e2eA = PaymentIntentFixtures.endToEndId()
            val e2eB = PaymentIntentFixtures.endToEndId()
            val existing =
                listOf(
                    "AMOUNT_MISMATCH" to e2eA,
                    "AMOUNT_MISMATCH" to e2eB,
                    "PAID_AFTER_EXPIRY" to e2eA,
                    "PAID_AFTER_FAILURE" to e2eA,
                    "DIFFERENT_END_TO_END_ID" to e2eB,
                ).map { (kind, e2e) -> insertDiscrepancy(database, held, kind, e2e) }
            val proof = PaymentIntentFixtures.endToEndId()
            val confirmed = succeededIntent(database, proof)

            migrateTo(MigrationVersion.LATEST)

            database
                .sql("SELECT id FROM payments.confirmation_discrepancy WHERE intent_id = :id")
                .param("id", held)
                .query(UUID::class.java)
                .list() shouldContainExactlyInAnyOrder existing
            val app = appClientOf(database)
            assertSoftly {
                listOf("dono" to database, "aplicação" to app).forEach { (role, client) ->
                    withClue(role) {
                        sqlStateOf { insertDiscrepancy(client, held, "AMOUNT_MISMATCH", e2eA) } shouldBe
                            UNIQUE_VIOLATION
                        sqlStateOf { insertDiscrepancy(client, held, "PAID_AFTER_EXPIRY", e2eA) } shouldBe
                            UNIQUE_VIOLATION
                        val fresh = PaymentIntentFixtures.endToEndId()
                        sqlStateOf { insertDiscrepancy(client, held, "UNKNOWN_KIND", fresh) } shouldBe CHECK_VIOLATION
                        sqlStateOf { succeededIntent(client, proof) } shouldBe UNIQUE_VIOLATION
                    }
                }
            }
            // O tipo novo, e um tipo diferente para a mesma observação, entram uma vez.
            insertDiscrepancy(app, held, "DUPLICATE_END_TO_END_ID", proof)
            sqlStateOf { insertDiscrepancy(database, held, "DUPLICATE_END_TO_END_ID", proof) } shouldBe
                UNIQUE_VIOLATION
            insertDiscrepancy(app, held, "PAID_AFTER_FAILURE", e2eB)
            database
                .sql("SELECT end_to_end_id FROM payments.payment_intent WHERE id = :id")
                .param("id", confirmed)
                .query(String::class.java)
                .single() shouldBe proof
        }
    }

    private fun insertDiscrepancy(
        client: JdbcClient,
        intent: UUID,
        kind: String,
        endToEndId: String,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                "INSERT INTO payments.confirmation_discrepancy " +
                    "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at) " +
                    "VALUES (:id, :intent, :kind, 10.00, :e2e, now())",
            ).param("id", id)
            .param("intent", intent)
            .param("kind", kind)
            .param("e2e", endToEndId)
            .update()
        return id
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
        val name = "payments_migration_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    /** Uma intenção no schema anterior à migração (sem validade nem `endToEndId`), com o motivo de falha em texto. */
    private fun legacyIntent(
        client: JdbcClient,
        status: String,
        provider: String,
        reference: String?,
        failureReason: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, failed_at, failure_reason, version)
                VALUES (:id, 'billing.folio-payment', 'billing.folio', gen_random_uuid(), 10.00, :provider, :status,
                    :reference, now(), CASE WHEN :status = 'SUCCEEDED' THEN now() END,
                    CASE WHEN :status = 'FAILED' THEN now() END, :reason, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("provider", provider)
            .param("status", status)
            .param("reference", reference)
            .param("reason", failureReason)
            .update()
        return id
    }

    /** Uma intenção confirmada de um provedor integrado, com o [endToEndId] da prova. */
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

    @Suppress("LongParameterList") // as colunas que cada caso varia
    private fun insertIntent(
        client: JdbcClient,
        status: String = "PENDING",
        provider: String = "PIX_TEST",
        reference: String? = null,
        amount: String = "10.00",
        failureReason: String? = null,
        expiresAt: String = "NULL",
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, failed_at, failure_reason, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), :amount, :provider, :status,
                    :reference, now(), CASE WHEN :status = 'SUCCEEDED' THEN now() END,
                    CASE WHEN :status = 'FAILED' THEN now() END, :reason, 0, $expiresAt)
                """.trimIndent(),
            ).param("id", id)
            .param("amount", BigDecimal(amount))
            .param("provider", provider)
            .param("status", status)
            .param("reference", reference ?: PaymentIdentifiers.newServerReference().takeIf { provider != "MANUAL" })
            .param("reason", failureReason)
            .update()
        return id
    }

    private fun insertRefund(
        client: JdbcClient,
        intent: UUID,
        amount: String,
        status: String = "REQUESTED",
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, succeeded_at,
                    version)
                VALUES (:id, :intent, :amount, :reference, :status, now(),
                    CASE WHEN :status = 'SUCCEEDED' THEN now() END, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("amount", BigDecimal(amount))
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("status", status)
            .update()
        return id
    }

    private fun update(
        client: JdbcClient,
        intent: UUID,
        change: String,
    ): String? =
        sqlStateOf {
            client.sql("UPDATE payments.payment_intent SET $change WHERE id = :id").param("id", intent).update()
        }

    private fun updateRefund(
        client: JdbcClient,
        refund: UUID,
        change: String,
    ): String? =
        sqlStateOf {
            client.sql("UPDATE payments.refund SET $change WHERE id = :id").param("id", refund).update()
        }

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val PREVIOUS_VERSION = "2026.11.20.1002"

        /** A última versão antes do índice único do `endToEndId` (D8 da E02 do M7). */
        const val BEFORE_HARDENING = "2026.11.23.1250"

        /** A última versão antes do primeiro índice único das divergências (V2026_11_23_1250). */
        const val BEFORE_PAID_AFTER_EXPIRY_INDEX = "2026.11.23.1200"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
