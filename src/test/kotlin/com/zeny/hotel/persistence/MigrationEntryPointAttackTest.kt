package com.zeny.hotel.persistence

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.zeny.hotel.shared.infrastructure.persistence.DatabaseRoleGuard
import com.zeny.hotel.shared.infrastructure.persistence.MigrationMain
import com.zeny.hotel.shared.infrastructure.persistence.MigrationSettings
import com.zeny.hotel.shared.infrastructure.persistence.ZenyFlywayConfiguration
import com.zeny.hotel.testsupport.PostgresContainer
import com.zeny.hotel.testsupport.SchemaOwnerPostgresContainer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.SQLException

/**
 * Ataques do testador à E14 do M8 (migrações fora da `api`): os atributos do dono dos schemas criado pelo script de
 * inicialização, a escrita no histórico do Flyway pelo papel da aplicação, o `DatabaseRoleGuard` diante do dono sem
 * superusuário (que já não é pego pelo `rolsuper`) e valores de linha no log de uma migração com falha.
 */
class MigrationEntryPointAttackTest {
    @Test
    fun `the schema owner has no privileged attribute and does not own the database`() {
        val superuser =
            JdbcClient.create(
                superuserDataSource(SchemaOwnerPostgresContainer.urlOf(SchemaOwnerPostgresContainer.DATABASE)),
            )

        val attributes =
            superuser
                .sql(
                    """
                    SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls, rolcanlogin
                    FROM pg_roles WHERE rolname = :owner
                    """.trimIndent(),
                ).param("owner", SchemaOwnerPostgresContainer.OWNER_USERNAME)
                .query { rs, _ -> (1..6).map { rs.getBoolean(it) } }
                .single()
        val databaseOwner =
            superuser
                .sql("SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = current_database()")
                .query(String::class.java)
                .single()

        assertSoftly {
            attributes shouldBe listOf(false, false, false, false, false, true)
            databaseOwner shouldNotBe SchemaOwnerPostgresContainer.OWNER_USERNAME
        }
    }

    @Test
    fun `the application role cannot write the flyway history migrated by the entry point`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        MigrationMain.migrate(settings(url)) shouldBe 0
        val app = JdbcClient.create(appDataSource(url))

        app.sql("SELECT count(*) FROM shared.flyway_schema_history").query(Int::class.java).single() shouldNotBe 0
        assertSoftly {
            listOf(
                "INSERT INTO shared.flyway_schema_history (installed_rank, description, type, script, installed_by, " +
                    "execution_time, success) VALUES (999999, 'x', 'SQL', 'x', 'x', 0, true)",
                "UPDATE shared.flyway_schema_history SET success = false",
                "DELETE FROM shared.flyway_schema_history",
                "TRUNCATE shared.flyway_schema_history",
            ).forEach { statement ->
                withClue(statement) { shouldThrow<SQLException> { execute(url, statement) } }
            }
        }
    }

    /**
     * Antes da E14, o dono dos schemas era o superusuário e o guarda o recusava pelo `rolsuper`. O dono novo não é
     * superusuário: apontado como papel da aplicação, o guarda ainda precisa recusá-lo pelo DDL.
     */
    @Test
    fun `the role guard refuses the non superuser schema owner as the application role`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        MigrationMain.migrate(settings(url)) shouldBe 0
        val ownerDataSource =
            DriverManagerDataSource(
                url,
                SchemaOwnerPostgresContainer.OWNER_USERNAME,
                SchemaOwnerPostgresContainer.ownerPassword,
            )
        val flyway =
            ZenyFlywayConfiguration
                .apply(
                    Flyway
                        .configure()
                        .dataSource(ownerDataSource)
                        .locations(ZenyFlywayConfiguration.DEFAULT_LOCATION),
                    PostgresContainer.APP_USERNAME,
                ).load()

        val problems = DatabaseRoleGuard(JdbcClient.create(ownerDataSource), flyway, emptyList()).problems()

        assertSoftly {
            problems shouldContainAll listOf("pode criar schemas no banco", "pode criar tabelas temporárias no banco")
            problems.filter { it.startsWith("é dono de ") }.shouldNotBeEmpty()
            problems shouldContain "pode criar objetos no schema shared"
        }
        DatabaseRoleGuard(JdbcClient.create(appDataSource(url)), flyway, emptyList()).problems().shouldBeEmpty()
    }

    /**
     * Na `api`, o datasource liga `logServerErrorDetail=false` (application.yaml), para o DETAIL do PostgreSQL, que
     * traz valores de linha ("Key (v)=(...) already exists"), não chegar ao log. A [MigrationMain] conecta com a URL
     * crua de `ZENY_DB_URL`, sem esse parâmetro: uma migração que falha sobre dados existentes (um `UNIQUE` novo sobre
     * dados de hóspede, por exemplo) leva os valores ao log do container de migração.
     */
    @Disabled(
        "defeito (testador, M8 E14): a MigrationMain não liga logServerErrorDetail=false na conexão do Flyway, e o " +
            "DETAIL do PostgreSQL leva valores de linha ao log do container de migração",
    )
    @Test
    fun `a failing migration does not log row values from the server error detail`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()

        val (status, log) = capturingLog { MigrationMain.migrate(settings(url), DEFAULT + DETAIL) }

        status shouldBe 1
        log shouldContain "entrypoint_detail_probe"
        log shouldNotContain ROW_VALUE
    }

    /** A mesma falha, com o parâmetro na URL de `ZENY_DB_URL`: a [MigrationMain] o respeita. */
    @Test
    fun `with logServerErrorDetail off in the url the row value stays out of the migration log`() {
        val withoutDetail = "${SchemaOwnerPostgresContainer.freshDatabase()}?logServerErrorDetail=false"

        val (status, log) = capturingLog { MigrationMain.migrate(settings(withoutDetail), DEFAULT + DETAIL) }

        status shouldBe 1
        log shouldContain "entrypoint_detail_probe"
        log shouldNotContain ROW_VALUE
    }

    /**
     * Controle da migração de prova: um Flyway montado direto, sem a [MigrationMain] e com a URL sem o parâmetro (o
     * padrão do driver), leva o valor de linha à mensagem da exceção. Sem isso, os dois testes acima passariam também
     * com uma migração de prova que não vazasse nada.
     */
    @Test
    fun `the probe migration leaks the row value through a connection without the protection`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        val flyway =
            ZenyFlywayConfiguration
                .apply(
                    Flyway
                        .configure()
                        .dataSource(
                            url,
                            SchemaOwnerPostgresContainer.OWNER_USERNAME,
                            SchemaOwnerPostgresContainer.ownerPassword,
                        ).locations(*(DEFAULT + DETAIL).toTypedArray()),
                    PostgresContainer.APP_USERNAME,
                ).load()

        val error = shouldThrow<FlywayException> { flyway.migrate() }

        generateSequence<Throwable>(error) { it.cause }.joinToString("\n") { it.message.orEmpty() } shouldContain
            ROW_VALUE
    }

    private fun settings(url: String) =
        MigrationSettings(
            url = url,
            owner = SchemaOwnerPostgresContainer.OWNER_USERNAME,
            ownerPassword = SchemaOwnerPostgresContainer.ownerPassword,
            appRole = PostgresContainer.APP_USERNAME,
        )

    private fun superuserDataSource(url: String) =
        DriverManagerDataSource(
            url,
            SchemaOwnerPostgresContainer.SUPERUSER,
            SchemaOwnerPostgresContainer.superuserPassword,
        )

    private fun appDataSource(url: String) =
        DriverManagerDataSource(url, PostgresContainer.APP_USERNAME, SchemaOwnerPostgresContainer.appPassword)

    private fun execute(
        url: String,
        statement: String,
    ) {
        appDataSource(url).connection.use { connection -> connection.createStatement().use { it.execute(statement) } }
    }

    /** O texto (mensagem e pilha) de todos os eventos de log da JVM durante o [block]. */
    private fun <T> capturingLog(block: () -> T): Pair<T, String> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(captured)
        val result =
            try {
                block()
            } finally {
                root.detachAppender(captured)
            }
        val text =
            captured.list.joinToString("\n") { event ->
                event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()
            }
        return result to text
    }

    private companion object {
        const val ROW_VALUE = "dado-pessoal-sigiloso"
        val DEFAULT = listOf(ZenyFlywayConfiguration.DEFAULT_LOCATION)
        val DETAIL = listOf("classpath:db/entrypointtest/detail")
    }
}
