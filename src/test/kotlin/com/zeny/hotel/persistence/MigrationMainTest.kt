package com.zeny.hotel.persistence

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.zeny.hotel.shared.infrastructure.persistence.MigrationMain
import com.zeny.hotel.shared.infrastructure.persistence.MigrationSettings
import com.zeny.hotel.shared.infrastructure.persistence.ModuleSchemasFlywayCustomizer
import com.zeny.hotel.shared.infrastructure.persistence.ZenyFlywayConfiguration
import com.zeny.hotel.testsupport.PostgresContainer
import com.zeny.hotel.testsupport.SchemaOwnerPostgresContainer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * O ponto de entrada de migração (M8 E14): as migrações rodam fora da `api`, num processo de uso único, com o dono dos
 * schemas **sem superusuário**, criado pelo script de inicialização do banco. Roda no [SchemaOwnerPostgresContainer],
 * que tem os três papéis da implantação distintos.
 */
class MigrationMainTest {
    private val container = SchemaOwnerPostgresContainer

    @Test
    fun `migrations apply with a non superuser schema owner`() {
        val url = container.urlOf(SchemaOwnerPostgresContainer.DATABASE)

        MigrationMain.migrate(settings(url)) shouldBe 0

        val superuser = JdbcClient.create(superuserDataSource(url))
        superuser
            .sql("SELECT rolsuper FROM pg_roles WHERE rolname = :owner")
            .param("owner", SchemaOwnerPostgresContainer.OWNER_USERNAME)
            .query(Boolean::class.java)
            .single() shouldBe false
        val owners =
            superuser
                .sql("SELECT nspname, pg_get_userbyid(nspowner) FROM pg_namespace")
                .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .list()
                .toMap()
        assertSoftly {
            moduleSchemas().forEach { schema ->
                withClue(schema) { owners[schema] shouldBe SchemaOwnerPostgresContainer.OWNER_USERNAME }
            }
        }
        superuser
            .sql("SELECT count(*) FROM shared.flyway_schema_history WHERE NOT success")
            .query(Int::class.java)
            .single() shouldBe 0
        superuser
            .sql("SELECT DISTINCT installed_by FROM shared.flyway_schema_history")
            .query(String::class.java)
            .list() shouldBe listOf(SchemaOwnerPostgresContainer.OWNER_USERNAME)
    }

    @Test
    fun `a second run with nothing pending succeeds`() {
        val url = container.urlOf(SchemaOwnerPostgresContainer.DATABASE)
        MigrationMain.migrate(settings(url)) shouldBe 0
        val before = historyRows(url)

        MigrationMain.migrate(settings(url)) shouldBe 0

        historyRows(url) shouldBe before
    }

    @Test
    fun `a failing migration returns 1 and logs the error`() {
        val url = container.freshDatabase()

        val (status, events) = capturingLog { MigrationMain.migrate(settings(url), DEFAULT + FAILING) }

        status shouldBe 1
        val errors = events.filter { it.level == Level.ERROR }
        errors.shouldNotBeEmpty()
        errors.joinToString("\n") { textOf(it) } shouldContain "syntax error"
    }

    @Test
    fun `the failure log names the error and never the password`() {
        val url = container.freshDatabase()

        val (status, events) = capturingLog { MigrationMain.migrate(settings(url), DEFAULT + FAILING) }

        status shouldBe 1
        events.shouldNotBeEmpty()
        events.joinToString("\n") { textOf(it) } shouldNotContain SchemaOwnerPostgresContainer.ownerPassword
        events.filter { it.loggerName == MigrationMain::class.java.name && it.level == Level.DEBUG }.shouldBeEmpty()
    }

    @Test
    fun `a superuser owner is refused before migrating`() {
        val url = container.freshDatabase()
        val superuserSettings =
            MigrationSettings(
                url = url,
                owner = SchemaOwnerPostgresContainer.SUPERUSER,
                ownerPassword = SchemaOwnerPostgresContainer.superuserPassword,
                appRole = PostgresContainer.APP_USERNAME,
            )

        val (status, events) = capturingLog { MigrationMain.migrate(superuserSettings) }

        status shouldBe 1
        JdbcClient
            .create(superuserDataSource(url))
            .sql("SELECT to_regclass('shared.flyway_schema_history') IS NULL")
            .query(Boolean::class.java)
            .single() shouldBe true
        events.filter { it.level == Level.ERROR }.joinToString("\n") { textOf(it) } shouldContain "README.md"
    }

    @Test
    fun `an older entry point succeeds over a newer additive migration`() {
        val url = container.freshDatabase()
        MigrationMain.migrate(settings(url), DEFAULT + FUTURE) shouldBe 0

        MigrationMain.migrate(settings(url)) shouldBe 0

        JdbcClient
            .create(superuserDataSource(url))
            .sql("SELECT count(*) FROM shared.flyway_schema_history WHERE version = '2099.01.01.0001' AND success")
            .query(Int::class.java)
            .single() shouldBe 1
    }

    @Test
    fun `missing variables are named, never valued`() {
        val env =
            mapOf(
                "ZENY_DB_URL" to container.urlOf(SchemaOwnerPostgresContainer.DATABASE),
                "ZENY_DB_MIGRATION_USERNAME" to SchemaOwnerPostgresContainer.OWNER_USERNAME,
                "ZENY_DB_USERNAME" to PostgresContainer.APP_USERNAME,
            )

        shouldThrow<IllegalArgumentException> { MigrationSettings.fromEnv(env) }.message!! shouldContain
            "ZENY_DB_MIGRATION_PASSWORD"
        shouldThrow<IllegalArgumentException> {
            MigrationSettings.fromEnv(env + ("ZENY_DB_MIGRATION_PASSWORD" to ""))
        }.message!! shouldContain "ZENY_DB_MIGRATION_PASSWORD"
        listOf("ZENY_DB_URL", "ZENY_DB_MIGRATION_USERNAME", "ZENY_DB_USERNAME").forEach { name ->
            withClue(name) {
                shouldThrow<IllegalArgumentException> {
                    MigrationSettings.fromEnv(env + ("ZENY_DB_MIGRATION_PASSWORD" to "x") - name)
                }.message!! shouldContain name
            }
        }
        val secret = "s3cr3t-owner-password"
        val settings = MigrationSettings.fromEnv(env + ("ZENY_DB_MIGRATION_PASSWORD" to secret))
        settings.ownerPassword shouldBe secret
        settings.toString() shouldNotContain secret
    }

    /**
     * O processo de verdade, como o container de migração o roda (`java -cp … MigrationMain`): sai com o código da
     * migração, loga em INFO (nada em DEBUG) e não escreve a senha; sem uma variável, sai com 1 e a nomeia.
     */
    @Test
    fun `the entry point process exits with the migration status and logs at INFO`() {
        val url = container.freshDatabase()
        val env =
            mapOf(
                "ZENY_DB_URL" to url,
                "ZENY_DB_MIGRATION_USERNAME" to SchemaOwnerPostgresContainer.OWNER_USERNAME,
                "ZENY_DB_MIGRATION_PASSWORD" to SchemaOwnerPostgresContainer.ownerPassword,
                "ZENY_DB_USERNAME" to PostgresContainer.APP_USERNAME,
            )

        val (status, output) = runEntryPoint(env)

        withClue(output) {
            status shouldBe 0
            output shouldNotContain " DEBUG "
            output shouldNotContain SchemaOwnerPostgresContainer.ownerPassword
        }
        historyRows(url).shouldNotBeEmpty()

        val (missingStatus, missingOutput) = runEntryPoint(env - "ZENY_DB_MIGRATION_PASSWORD")
        withClue(missingOutput) {
            missingStatus shouldBe 1
            missingOutput shouldContain "ZENY_DB_MIGRATION_PASSWORD"
        }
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

    private fun historyRows(url: String): List<String> =
        JdbcClient
            .create(superuserDataSource(url))
            .sql(
                "SELECT installed_rank || ':' || coalesce(version, '') FROM shared.flyway_schema_history " +
                    "ORDER BY installed_rank",
            ).query { rs, _ -> rs.getString(1) }
            .list()

    private fun moduleSchemas(): List<String> =
        ModuleSchemasFlywayCustomizer.moduleSchemas(
            PathMatchingResourcePatternResolver()
                .getResources("classpath*:${ModuleSchemasFlywayCustomizer.ROOT}/*/*.sql")
                .map { it.url.toString() },
        )

    /** Os eventos de log de toda a JVM (logger raiz) durante o [block]. */
    private fun <T> capturingLog(block: () -> T): Pair<T, List<ILoggingEvent>> {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(captured)
        val result =
            try {
                block()
            } finally {
                root.detachAppender(captured)
            }
        return result to captured.list.toList()
    }

    /** Mensagem formatada mais a pilha da exceção, se houver. */
    private fun textOf(event: ILoggingEvent): String =
        event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()

    private fun runEntryPoint(env: Map<String, String>): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val output = Files.createTempFile("migration-main", ".log")
        try {
            val process =
                ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), MigrationMain::class.java.name)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .also { builder ->
                        builder.environment().keys.removeIf { it.startsWith("ZENY_") }
                        builder.environment().putAll(env)
                    }.start()
            if (!process.waitFor(ENTRY_POINT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("o ponto de entrada não terminou em $ENTRY_POINT_TIMEOUT_SECONDS s")
            }
            return process.exitValue() to Files.readString(output)
        } finally {
            Files.deleteIfExists(output)
        }
    }

    private companion object {
        const val ENTRY_POINT_TIMEOUT_SECONDS = 120L
        val DEFAULT = listOf(ZenyFlywayConfiguration.DEFAULT_LOCATION)
        val FAILING = listOf("classpath:db/entrypointtest/failing")
        val FUTURE = listOf("classpath:db/entrypointtest/future")
    }
}
