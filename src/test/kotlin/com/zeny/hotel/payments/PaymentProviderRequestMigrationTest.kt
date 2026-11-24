package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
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
 * A tabela dos pedidos ao provedor (D1 da E14 do M7): colunas fixas imutáveis, só as transições da D1, nunca apagada,
 * formatos e coerência por `CHECK`, a devolução sempre da própria intenção (FK composta, com a restrição única nova em
 * `payments.refund`, que aplica sobre as devoluções que já existem) e um pedido por recurso. Tudo vale para o dono e
 * para o papel da aplicação.
 */
@IntegrationTest
class PaymentProviderRequestMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the new unique constraint of payments refund applies over existing refunds`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val intent = insertIntent(database, status = "SUCCEEDED")
            val refund = insertRefund(database, intent, "4.00")

            migrateTo(MigrationVersion.LATEST)

            database
                .sql(
                    "SELECT convalidated FROM pg_constraint WHERE conname = 'refund_id_intent_uk' " +
                        "AND conrelid = 'payments.refund'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe true
            database
                .sql("SELECT count(*) FROM payments.refund WHERE id = :id AND intent_id = :intent")
                .param("id", refund)
                .param("intent", intent)
                .query(Long::class.java)
                .single() shouldBe 1L
            insertRequest(database, intent, operation = "REFUND", refund = refund)
        }
    }

    @Test
    fun `fixed columns never change`() {
        val intent = insertIntent(owner)
        val other = insertIntent(owner)
        val request = insertRequest(owner, intent)

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "id = gen_random_uuid()",
                        "operation = 'START_TERMINAL_OPERATION'",
                        "provider = 'OTHER_PSP'",
                        "payment_intent_id = '$other'",
                        "idempotency_reference = '${PaymentIdentifiers.newServerReference()}'",
                        "created_at = created_at - interval '1 day'",
                    ).forEach { change ->
                        withClue(change) { update(client, request, change) shouldBe RESTRICT_VIOLATION }
                    }
                }
            }
        }
    }

    @Test
    fun `the refund line of a request never changes`() {
        val intent = insertIntent(owner, status = "SUCCEEDED", amount = "20.00")
        val refund = insertRefund(owner, intent, "5.00")
        val another = insertRefund(owner, intent, "5.00")
        val request = insertRequest(owner, intent, operation = "REFUND", refund = refund)

        roles.forEach { (role, client) ->
            withClue(role) { update(client, request, "refund_id = '$another'") shouldBe RESTRICT_VIOLATION }
        }
    }

    @Test
    fun `only the D1 transitions are accepted`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    val intent = insertIntent(owner)
                    val request = insertRequest(owner, intent)
                    update(client, request, "status = 'DISMISSED'") shouldBe RESTRICT_VIOLATION
                    update(client, request, FAIL) shouldBe null
                    update(client, request, "last_failure = 'OTHER'") shouldBe RESTRICT_VIOLATION
                    update(client, request, SENT) shouldBe RESTRICT_VIOLATION
                    update(client, request, "status = 'PENDING', attempts = 0, last_failure = NULL") shouldBe null
                    update(client, request, FAIL) shouldBe null
                    update(client, request, "status = 'DISMISSED'") shouldBe null
                    update(client, request, "status = 'FAILED'") shouldBe RESTRICT_VIOLATION
                    update(client, request, "attempts = attempts + 1") shouldBe RESTRICT_VIOLATION

                    val sent = insertRequest(owner, insertIntent(owner))
                    update(client, sent, SENT) shouldBe null
                    listOf("status = 'FAILED', last_failure = 'X'", "status = 'PENDING'", "attempts = 3").forEach {
                        withClue(it) { update(client, sent, it) shouldBe RESTRICT_VIOLATION }
                    }
                }
            }
        }
    }

    @Test
    fun `leaving FAILED keeps the mark and its environment`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                val request = insertRequest(owner, insertIntent(owner))
                update(owner, request, CLAIM) shouldBe null
                update(owner, request, "$FAIL, claim_token = NULL, claimed_until = NULL") shouldBe null
                update(client, request, "status = 'PENDING', in_flight = false, claimed_environment = NULL")
                    .shouldBe(RESTRICT_VIOLATION)
                update(client, request, "status = 'PENDING', claimed_environment = 'PRODUCTION'")
                    .shouldBe(RESTRICT_VIOLATION)
                update(client, request, "status = 'DISMISSED', in_flight = false, claimed_environment = NULL")
                    .shouldBe(RESTRICT_VIOLATION)
                update(client, request, "status = 'PENDING', last_failure = NULL") shouldBe null
            }
        }
    }

    @Test
    fun `a request is never deleted`() {
        val request = insertRequest(owner, insertIntent(owner))
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf {
                    client.sql("DELETE FROM payments.provider_request WHERE id = :id").param("id", request).update()
                } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    @Test
    fun `a request is born pending, without attempts, mark, claim nor result`() {
        val intent = insertIntent(owner)
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "status = 'FAILED', last_failure = 'VALIDATION'",
                        "status = 'CANCELLED'",
                        "attempts = 1",
                        "$CLAIM",
                        "remote_ref = '$TXID'",
                        "last_failure = 'VALIDATION'",
                        "sent_at = now()",
                    ).forEach { columns ->
                        withClue(columns) {
                            sqlStateOf { insertRequest(client, intent, born = columns) } shouldBe
                                CHECK_VIOLATION
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `formats and coherence are checked`() {
        val intent = insertIntent(owner, status = "SUCCEEDED", amount = "20.00")
        val refund = insertRefund(owner, intent, "5.00")
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    val inserts: List<Pair<String, () -> Unit>> =
                        listOf(
                            "operação desconhecida" to { insertRequest(client, intent, operation = "CAPTURE") },
                            "MANUAL" to { insertRequest(client, intent, provider = "MANUAL") },
                            "provedor minúsculo" to { insertRequest(client, intent, provider = "pix_test") },
                            "cobrança com devolução" to { insertRequest(client, intent, refund = refund) },
                            "devolução sem linha" to { insertRequest(client, intent, operation = "REFUND") },
                            "referência com dígito" to
                                { insertRequest(client, intent, reference = "a".repeat(31) + "1") },
                            "referência curta" to { insertRequest(client, intent, reference = "abc") },
                        )
                    inserts.forEach { (name, insert) -> withClue(name) { sqlStateOf(insert) shouldBe CHECK_VIOLATION } }

                    val request = insertRequest(owner, insertIntent(owner))
                    listOf(
                        "attempts = -1",
                        "in_flight = true",
                        "claimed_environment = 'HOMOLOGATION'",
                        "in_flight = true, claimed_environment = 'SANDBOX'",
                        "claimed_until = now()",
                        "claim_token = gen_random_uuid()",
                        "claim_token = gen_random_uuid(), claimed_until = now()",
                        "last_failure = 'Recusado pelo banco'",
                        "status = 'FAILED'",
                        "status = 'FAILED', last_failure = 'VALIDATION', $CLAIM",
                        "status = 'SENT', sent_at = now()",
                        "status = 'SENT', remote_ref = '$TXID'",
                        "status = 'SENT', remote_ref = 'ORD-123', sent_at = now()",
                        "status = 'SENT', remote_ref = '$TXID', sent_at = now(), in_flight = true, " +
                            "claimed_environment = 'HOMOLOGATION'",
                        "remote_ref = '$TXID'",
                        "sent_at = now()",
                    ).forEach { change ->
                        withClue(change) { update(client, request, change) shouldBe CHECK_VIOLATION }
                    }
                }
            }
        }
    }

    @Test
    fun `a refund request points to a refund line of its own intent`() {
        val intent = insertIntent(owner, status = "SUCCEEDED")
        val stranger = insertIntent(owner, status = "SUCCEEDED")
        val refund = insertRefund(owner, stranger, "1.00")
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, intent, operation = "REFUND", refund = refund) } shouldBe
                    FOREIGN_KEY_VIOLATION
                sqlStateOf { insertRequest(client, UuidV7.generate()) } shouldBe FOREIGN_KEY_VIOLATION
            }
        }
    }

    @Test
    fun `one request per resource`() {
        val intent = insertIntent(owner, status = "SUCCEEDED", amount = "20.00")
        val refund = insertRefund(owner, intent, "5.00")
        val reference = PaymentIdentifiers.newServerReference()
        insertRequest(owner, intent, reference = reference)
        insertRequest(owner, intent, operation = "REFUND", refund = refund)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertRequest(client, intent) } shouldBe UNIQUE_VIOLATION
                sqlStateOf { insertRequest(client, intent, operation = "REFUND", refund = refund) } shouldBe
                    UNIQUE_VIOLATION
                sqlStateOf { insertRequest(client, insertIntent(owner), reference = reference) } shouldBe
                    UNIQUE_VIOLATION
            }
        }
    }

    /**
     * Um banco novo no mesmo servidor, migrado em etapas pela configuração da aplicação ([migrateTo] até a versão
     * pedida), para gravar linhas na versão anterior do schema. Removido no fim.
     */
    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_request_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private fun insertIntent(
        client: JdbcClient,
        status: String = "PENDING",
        amount: String = "10.00",
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), :amount, 'PIX_TEST', :status,
                    :reference, now(), CASE WHEN :status = 'SUCCEEDED' THEN now() END, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("amount", BigDecimal(amount))
            .param("status", status)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun insertRefund(
        client: JdbcClient,
        intent: UUID,
        amount: String,
    ): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, :amount, :reference, 'REQUESTED', now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("intent", intent)
            .param("amount", BigDecimal(amount))
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    /**
     * Um pedido gravado por SQL, pendente e sem marca; [born] (`coluna = valor, …`) troca ou acrescenta colunas para
     * forçar um nascimento fora da D1.
     */
    @Suppress("LongParameterList") // as colunas que cada caso varia
    private fun insertRequest(
        client: JdbcClient,
        intent: UUID,
        operation: String = "CREATE_PIX_CHARGE",
        provider: String = "PIX_TEST",
        refund: UUID? = null,
        reference: String = PaymentIdentifiers.newServerReference(),
        born: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        val columns =
            linkedMapOf(
                "id" to ":id",
                "operation" to ":operation",
                "provider" to ":provider",
                "payment_intent_id" to ":intent",
                "refund_id" to ":refund",
                "idempotency_reference" to ":reference",
                "status" to "'PENDING'",
                "attempts" to "0",
                "next_attempt_at" to "now()",
                "in_flight" to "false",
                "created_at" to "now()",
                "updated_at" to "now()",
                "version" to "0",
            ) + born?.let(::assignments).orEmpty()
        client
            .sql(
                "INSERT INTO payments.provider_request (${columns.keys.joinToString()}) " +
                    "VALUES (${columns.values.joinToString()})",
            ).param("id", id)
            .param("operation", operation)
            .param("provider", provider)
            .param("intent", intent)
            .param("refund", refund)
            .param("reference", reference)
            .update()
        return id
    }

    /** `a = 1, b = 'x'` como mapa de coluna para valor SQL. */
    private fun assignments(sql: String): Map<String, String> =
        Regex("""(\w+) = ('[^']*'|[^,]+)""").findAll(sql).associate { it.groupValues[1] to it.groupValues[2].trim() }

    private fun update(
        client: JdbcClient,
        request: UUID,
        change: String,
    ): String? =
        runCatching {
            client.sql("UPDATE payments.provider_request SET $change WHERE id = :id").param("id", request).update()
        }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val PREVIOUS_VERSION = "2026.11.21.1300"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        val TXID = PaymentIdentifiers.newServerReference()
        const val FAIL = "status = 'FAILED', last_failure = 'VALIDATION'"
        const val CLAIM =
            "in_flight = true, claimed_environment = 'HOMOLOGATION', claim_token = gen_random_uuid(), " +
                "claimed_until = now() + interval '1 minute'"
        val SENT = "status = 'SENT', remote_ref = '$TXID', sent_at = now()"
    }
}
