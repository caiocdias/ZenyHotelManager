package com.zeny.hotel.persistence

import com.zeny.hotel.ZenyHotelApplication
import com.zeny.hotel.shared.infrastructure.persistence.DatabaseRoleGuard
import com.zeny.hotel.shared.infrastructure.persistence.FlywayMode
import com.zeny.hotel.shared.infrastructure.persistence.FlywayModeStrategy
import com.zeny.hotel.shared.infrastructure.persistence.MigrationMain
import com.zeny.hotel.shared.infrastructure.persistence.MigrationSettings
import com.zeny.hotel.shared.infrastructure.persistence.ZenyFlywayConfiguration
import com.zeny.hotel.testsupport.FILES_PURGE_DEFERRED
import com.zeny.hotel.testsupport.FNRH_SEND_DEFERRED
import com.zeny.hotel.testsupport.GUESTS_REKEY_DEFERRED
import com.zeny.hotel.testsupport.GUESTS_SENSITIVE_PURGE_DEFERRED
import com.zeny.hotel.testsupport.INVENTORY_HORIZON_DEFERRED
import com.zeny.hotel.testsupport.LOST_FOUND_EXPIRY_DEFERRED
import com.zeny.hotel.testsupport.OUTBOX_PURGE_DEFERRED
import com.zeny.hotel.testsupport.PRINTING_MAINTENANCE_DEFERRED
import com.zeny.hotel.testsupport.PROVISIONAL_EXPIRY_DEFERRED
import com.zeny.hotel.testsupport.PostgresContainer
import com.zeny.hotel.testsupport.RESUBMISSION_JOB_DEFERRED
import com.zeny.hotel.testsupport.SchemaOwnerPostgresContainer
import com.zeny.hotel.testsupport.TestAuthInitializer
import com.zeny.hotel.testsupport.TestEncryptionKeysInitializer
import com.zeny.hotel.testsupport.TestStorageInitializer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.logging.LoggingSystem
import org.springframework.boot.logging.LoggingSystemProperty
import org.springframework.boot.logging.logback.RollingPolicySystemProperty
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * O modo do Flyway na `api` (M8 E14, `zeny.flyway.mode`, variável `ZENY_FLYWAY_MODE`): em `validate` (o padrão) a
 * partida só confere o banco, com o DataSource da aplicação e sem credencial de migração, e recusa migração pendente;
 * uma migração aditiva mais nova já aplicada (rollback de versão da `api`) não impede a partida.
 *
 * Cada caso tem um banco próprio no [SchemaOwnerPostgresContainer], migrado antes pelo ponto de entrada de migração
 * ([MigrationMain]) com o dono dos schemas sem superusuário, como na implantação.
 */
class FlywayModeTest {
    @Test
    fun `validate mode boots with the application role and no migration credentials`() {
        val context = validatedProdContext

        context.getBean(FlywayModeStrategy::class.java).mode shouldBe FlywayMode.VALIDATE
        context.getBean(DatabaseRoleGuard::class.java).problems().shouldBeEmpty()
        context.environment.getProperty("spring.flyway.user").shouldBeNull()
        context.environment.getProperty("spring.flyway.password").shouldBeNull()
        currentUserOf(context.getBean(Flyway::class.java)) shouldBe PostgresContainer.APP_USERNAME
    }

    /**
     * A migração pendente é uma aditiva só de teste, de versão acima de todas: a última de produção, se ficasse
     * pendente, poderia ser justamente a que dá ao papel da aplicação a leitura do histórico, e a recusa viria pela
     * falta de privilégio, não pela pendência.
     */
    @Test
    fun `validate mode refuses to boot with a pending migration`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        MigrationMain.migrate(settings(url), APPLICATION_LOCATIONS) shouldBe 0

        val error =
            shouldThrow<Exception> { startContext(url, "prod", APPLICATION_LOCATIONS + FUTURE_LOCATION).close() }

        val flywayError =
            generateSequence<Throwable>(
                error,
            ) { it.cause }.filterIsInstance<FlywayException>().firstOrNull()
        flywayError.shouldNotBeNull().message!! shouldContain FUTURE_VERSION
    }

    @Test
    fun `validate mode tolerates a newer additive migration already applied`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        MigrationMain.migrate(settings(url), APPLICATION_LOCATIONS + FUTURE_LOCATION) shouldBe 0

        startContext(url, "prod", APPLICATION_LOCATIONS).use { context ->
            context.getBean(FlywayModeStrategy::class.java).mode shouldBe FlywayMode.VALIDATE
            context.getBean(DatabaseRoleGuard::class.java).problems().shouldBeEmpty()
        }
    }

    @Test
    fun `an explicit validate mode wins over the local profile`() {
        val url = SchemaOwnerPostgresContainer.freshDatabase()
        MigrationMain.migrate(settings(url), APPLICATION_LOCATIONS) shouldBe 0

        startContext(url, "local", APPLICATION_LOCATIONS, "--zeny.flyway.mode=validate").use { context ->
            context.environment.getProperty("spring.flyway.user").shouldNotBeNull()
            context.getBean(FlywayModeStrategy::class.java).mode shouldBe FlywayMode.VALIDATE
            currentUserOf(context.getBean(Flyway::class.java)) shouldBe PostgresContainer.APP_USERNAME
        }
    }

    @Test
    fun `the application flyway configuration matches the migration entry point`() {
        val application = validatedProdContext.getBean(Flyway::class.java).configuration
        val entryPoint =
            ZenyFlywayConfiguration
                .apply(
                    Flyway.configure().locations(ZenyFlywayConfiguration.DEFAULT_LOCATION),
                    PostgresContainer.APP_USERNAME,
                ).load()
                .configuration

        application.schemas.toList() shouldBe entryPoint.schemas.toList()
        application.defaultSchema shouldBe entryPoint.defaultSchema
        application.table shouldBe entryPoint.table
        application.placeholders["app_role"] shouldBe entryPoint.placeholders["app_role"]
        application.locations.map { it.toString() }.filter { it.endsWith("db/migration") } shouldBe
            entryPoint.locations.map { it.toString() }
    }

    private fun currentUserOf(flyway: Flyway): String =
        JdbcClient
            .create(flyway.configuration.dataSource)
            .sql("SELECT current_user")
            .query(String::class.java)
            .single()

    companion object {
        /** As migrações dos contextos de teste: as de produção e as de apoio (como `TEST_MIGRATIONS`). */
        private val APPLICATION_LOCATIONS =
            listOf(ZenyFlywayConfiguration.DEFAULT_LOCATION, "classpath:db/testmigration")
        private const val FUTURE_LOCATION = "classpath:db/entrypointtest/future"
        private const val FUTURE_VERSION = "2099.01.01.0001"

        private val validatedProdContextDelegate =
            lazy {
                val url = SchemaOwnerPostgresContainer.freshDatabase()
                check(MigrationMain.migrate(settings(url), APPLICATION_LOCATIONS) == 0) { "migração falhou" }
                startContext(url, "prod", APPLICATION_LOCATIONS)
            }

        /** Um contexto `prod` sobre um banco migrado pelo ponto de entrada, com o modo padrão. */
        private val validatedProdContext by validatedProdContextDelegate

        @JvmStatic
        @AfterAll
        fun closeContext() {
            if (validatedProdContextDelegate.isInitialized()) validatedProdContext.close()
        }

        private fun settings(url: String) =
            MigrationSettings(
                url = url,
                owner = SchemaOwnerPostgresContainer.OWNER_USERNAME,
                ownerPassword = SchemaOwnerPostgresContainer.ownerPassword,
                appRole = PostgresContainer.APP_USERNAME,
            )

        /**
         * O contexto completo sobre o banco [url], com o papel da aplicação no datasource, as migrações de
         * [locations] e nenhuma credencial do Flyway: só o profile e os [extraArgs] decidem o modo.
         *
         * Sobe sem mexer no logging da JVM ([withoutSpringLogging]): o logback é um só por JVM e o Spring Boot o
         * configura só no primeiro contexto, a partir de propriedades do sistema que ele grava e nunca apaga. Um
         * contexto `prod` daqui deixaria o console em JSON (ECS) para os contextos dos testes seguintes, que leem o log
         * em texto (`CapturedOutput`).
         */
        private fun startContext(
            url: String,
            profile: String,
            locations: List<String>,
            vararg extraArgs: String,
        ): ConfigurableApplicationContext = withoutSpringLogging { buildContext(url, profile, locations, *extraArgs) }

        /**
         * Roda [block] com o `LoggingSystem` do Spring Boot desligado (`none`), para o contexto criado nele não
         * configurar nem limpar o logback da JVM, e devolve no fim as propriedades do sistema do logging do Spring
         * Boot (`CONSOLE_LOG_STRUCTURED_FORMAT` e as demais de [LoggingSystemProperty] e
         * [RollingPolicySystemProperty]), que o contexto grava mesmo assim e que valeriam para o próximo contexto que
         * configurar o logback. Os testes da JVM rodam em sequência.
         */
        private fun <T> withoutSpringLogging(block: () -> T): T {
            val names =
                listOf(LoggingSystem.SYSTEM_PROPERTY) +
                    LoggingSystemProperty.entries.map { it.environmentVariableName } +
                    RollingPolicySystemProperty.entries.map { it.environmentVariableName }
            val previous = names.associateWith { System.getProperty(it) }
            System.setProperty(LoggingSystem.SYSTEM_PROPERTY, LoggingSystem.NONE)
            try {
                return block()
            } finally {
                previous.forEach { (name, value) ->
                    if (value == null) System.clearProperty(name) else System.setProperty(name, value)
                }
            }
        }

        private fun buildContext(
            url: String,
            profile: String,
            locations: List<String>,
            vararg extraArgs: String,
        ): ConfigurableApplicationContext =
            SpringApplicationBuilder(ZenyHotelApplication::class.java)
                .profiles(profile)
                .initializers(
                    ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                        TestPropertyValues
                            .of(
                                "spring.datasource.url=$url",
                                "spring.datasource.username=${PostgresContainer.APP_USERNAME}",
                                "spring.datasource.password=${SchemaOwnerPostgresContainer.appPassword}",
                            ).applyTo(context)
                    },
                    TestEncryptionKeysInitializer(),
                    TestAuthInitializer(),
                    TestStorageInitializer(),
                )
                // Como argumentos de linha de comando: `properties()` teria prioridade abaixo do application.yaml.
                .run(
                    "--spring.flyway.locations=${locations.joinToString(",")}",
                    "--$RESUBMISSION_JOB_DEFERRED",
                    "--$OUTBOX_PURGE_DEFERRED",
                    "--$FILES_PURGE_DEFERRED",
                    "--$GUESTS_REKEY_DEFERRED",
                    "--$GUESTS_SENSITIVE_PURGE_DEFERRED",
                    "--$INVENTORY_HORIZON_DEFERRED",
                    "--$PROVISIONAL_EXPIRY_DEFERRED",
                    "--$FNRH_SEND_DEFERRED",
                    "--$PRINTING_MAINTENANCE_DEFERRED",
                    "--$LOST_FOUND_EXPIRY_DEFERRED",
                    "--server.port=0",
                    *extraArgs,
                )
    }
}
