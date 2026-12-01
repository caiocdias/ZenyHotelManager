package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.PostgresContainer
import io.kotest.assertions.assertSoftly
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
import java.sql.Types
import java.util.UUID

/**
 * A migração da divergência `PROVIDER` de `card_authorization_report` (D9 da E23 do M7): os reportes que já existem
 * seguem válidos, intactos e `CLIENT_REPORT`; a divergência do provedor não tem quem reportou nem NSU e só existe como
 * aprovada, `DISCREPANCY`, da pré-autorização; uma por pré-autorização e tipo; o reporte do cliente segue exigindo o
 * NSU aprovado; a tabela segue *append-only*. Tudo vale para o dono do banco e para o papel da aplicação.
 */
@IntegrationTest
class ProviderCardAuthorizationReportMigrationTest(
    @Autowired private val flyway: Flyway,
    @Autowired jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `the existing reports stay valid and unchanged and become CLIENT_REPORT`() {
        withScratchDatabase { database, migrateTo ->
            migrateTo(MigrationVersion.fromVersion(PREVIOUS_VERSION))
            val authorization = insertAuthorization(database)
            val approved = insertReport(database, authorization, nsu = "NSU1", reportedBy = UUID.randomUUID())
            val declined = insertReport(database, authorization, result = "DECLINED", outcome = "DECLINED", nsu = null)
            val before = listOf(approved, declined).associateWith { checksum(database, it) }

            migrateTo(MigrationVersion.LATEST)

            before.forEach { (id, checksum) -> checksum(database, id) shouldBe checksum }
            database
                .sql("SELECT DISTINCT source FROM payments.card_authorization_report")
                .query(String::class.java)
                .list() shouldBe listOf("CLIENT_REPORT")
            database
                .sql(
                    "SELECT bool_and(convalidated) FROM pg_constraint " +
                        "WHERE conrelid = 'payments.card_authorization_report'::regclass",
                ).query(Boolean::class.java)
                .single() shouldBe true
        }
    }

    @Test
    fun `a provider discrepancy has no reporter and no NSU, and only exists as approved DISCREPANCY`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    val authorization = insertAuthorization(owner)
                    val valid = ProviderReport(authorization)
                    val rejected =
                        mapOf<String, (ProviderReport) -> Unit>(
                            "com quem reportou" to { it.copy(reportedBy = UUID.randomUUID()).insert(client) },
                            "com NSU" to { it.copy(nsu = "NSU1").insert(client) },
                            "recusada" to { it.copy(result = "DECLINED", outcome = "DECLINED").insert(client) },
                            "aplicada" to { it.copy(outcome = "RECORDED").insert(client) },
                            "da liberação" to { it.copy(kind = "RELEASE").insert(client) },
                            "origem desconhecida" to { it.copy(source = "ANY").insert(client) },
                        )
                    rejected.forEach { (name, insert) ->
                        withClue(name) { sqlStateOf { insert(valid) } shouldBe CHECK_VIOLATION }
                    }
                    valid.insert(client)
                }
            }
        }
    }

    @Test
    fun `one provider discrepancy per authorization and kind, and the client report still demands the NSU`() {
        val authorization = insertAuthorization(owner)
        insertReport(owner, authorization, source = "PROVIDER", nsu = null)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertReport(client, authorization, source = "PROVIDER", nsu = null) } shouldBe
                    UNIQUE_VIOLATION
                // O reporte do cliente aprovado sem NSU continua recusado.
                sqlStateOf { insertReport(client, authorization, nsu = null) } shouldBe CHECK_VIOLATION
                // O do cliente e o da liberação convivem com a divergência do provedor.
                insertReport(client, authorization, nsu = newNsu())
                insertReport(client, insertAuthorization(owner), source = "PROVIDER", nsu = null)
            }
        }
    }

    @Test
    fun `the reports stay append-only`() {
        val authorization = insertAuthorization(owner)
        val report = insertReport(owner, authorization, source = "PROVIDER", nsu = null)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf {
                    client
                        .sql("UPDATE payments.card_authorization_report SET amount = 11.00 WHERE id = :id")
                        .param("id", report)
                        .update()
                }.let { it == RESTRICT_VIOLATION || it == INSUFFICIENT_PRIVILEGE } shouldBe true
                sqlStateOf {
                    client
                        .sql("DELETE FROM payments.card_authorization_report WHERE id = :id")
                        .param("id", report)
                        .update()
                }.let { it == RESTRICT_VIOLATION || it == INSUFFICIENT_PRIVILEGE } shouldBe true
            }
        }
    }

    /** Uma divergência `PROVIDER` válida; cada teste de recusa muda uma coluna. */
    private data class ProviderReport(
        val authorization: UUID,
        val kind: String = "PRE_AUTHORIZATION",
        val nsu: String? = null,
        val result: String = "APPROVED",
        val outcome: String = "DISCREPANCY",
        val reportedBy: UUID? = null,
        val source: String = "PROVIDER",
    )

    private fun ProviderReport.insert(client: JdbcClient) {
        insertReport(client, authorization, source, kind, nsu, result, outcome, reportedBy)
    }

    private fun checksum(
        client: JdbcClient,
        id: UUID,
    ): String =
        client
            .sql(
                "SELECT concat_ws('|', authorization_id, kind, terminal_id, nsu, amount, result, outcome, " +
                    "reported_by, reported_at) FROM payments.card_authorization_report WHERE id = :id",
            ).param("id", id)
            .query(String::class.java)
            .single()

    private fun withScratchDatabase(block: (JdbcClient, (MigrationVersion) -> Unit) -> Unit) {
        val name = "payments_provrep_${UuidV7.generate().toString().takeLast(SUFFIX).replace("-", "")}"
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

    private fun insertAuthorization(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'PENDING',
                    now() + interval '15 minutes', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos do reporte do cliente como padrão
    private fun insertReport(
        client: JdbcClient,
        authorization: UUID,
        source: String? = null,
        kind: String = "PRE_AUTHORIZATION",
        nsu: String? = newNsu(),
        result: String = "APPROVED",
        outcome: String = if (source == "PROVIDER") "DISCREPANCY" else "RECORDED",
        reportedBy: UUID? = null,
    ): UUID {
        val id = UuidV7.generate()
        val sourceColumn = if (source == null) "" else ", source"
        val sourceValue = if (source == null) "" else ", :source"
        val statement =
            client
                .sql(
                    """
                    INSERT INTO payments.card_authorization_report (id, authorization_id, kind, terminal_id, nsu,
                        amount, result, outcome, reported_by, reported_at$sourceColumn)
                    VALUES (:id, :authorization, :kind, 'T-01', :nsu, 10.00, :result, :outcome, :reportedBy,
                        now()$sourceValue)
                    """.trimIndent(),
                ).param("id", id)
                .param("authorization", authorization)
                .param("kind", kind)
                .param("nsu", nsu, Types.VARCHAR)
                .param("result", result)
                .param("outcome", outcome)
                .param("reportedBy", reportedBy, Types.OTHER)
        (if (source == null) statement else statement.param("source", source)).update()
        return id
    }

    /** Um NSU válido (`^[A-Z0-9]{1,20}$`, com menos de 13 dígitos) e único. */
    private fun newNsu(): String =
        "N" +
            UuidV7
                .generate()
                .toString()
                .replace("-", "")
                .takeLast(SUFFIX)
                .uppercase()

    private fun sqlStateOf(statement: () -> Unit): String? =
        runCatching(statement).exceptionOrNull()?.let {
            ((it as DataAccessException).mostSpecificCause as SQLException).sqlState
        }

    private companion object {
        const val PREVIOUS_VERSION = "2026.12.01.1300"
        const val POSTGRES_PORT = 5432
        const val SUFFIX = 12
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
    }
}
