package com.zeny.hotel.shared.infrastructure.persistence

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.postgresql.ds.PGSimpleDataSource
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.system.exitProcess

/**
 * Conexão do ponto de entrada de migração ([MigrationMain]), lida do ambiente do container de migração: a URL do banco
 * (`ZENY_DB_URL`), o dono dos schemas (`ZENY_DB_MIGRATION_USERNAME`/`ZENY_DB_MIGRATION_PASSWORD`) e o nome do papel da
 * aplicação (`ZENY_DB_USERNAME`, só o nome, para o placeholder `app_role`; a senha dele não é usada).
 */
data class MigrationSettings(
    val url: String,
    val owner: String,
    val ownerPassword: String,
    val appRole: String,
) {
    /** Sem a senha, e sem a parte de parâmetros da URL (que poderia trazer uma). */
    override fun toString(): String =
        "MigrationSettings(url=${url.substringBefore('?')}, owner=$owner, ownerPassword=****, appRole=$appRole)"

    companion object {
        const val URL = "ZENY_DB_URL"
        const val OWNER = "ZENY_DB_MIGRATION_USERNAME"
        const val OWNER_PASSWORD = "ZENY_DB_MIGRATION_PASSWORD"
        const val APP_ROLE = "ZENY_DB_USERNAME"

        /** Lê as variáveis de [env]; ausente ou vazia, [IllegalArgumentException] com o nome dela (nunca o valor). */
        fun fromEnv(env: Map<String, String>): MigrationSettings =
            MigrationSettings(
                url = required(env, URL),
                owner = required(env, OWNER),
                ownerPassword = required(env, OWNER_PASSWORD),
                appRole = required(env, APP_ROLE),
            )

        private fun required(
            env: Map<String, String>,
            name: String,
        ): String = env[name]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Defina a variável $name")
    }
}

/**
 * Ponto de entrada de migração (M8 E14), sem Spring: aplica as migrações Flyway com o dono dos schemas e termina. É o
 * comando do container de migração, que roda antes da `api` na mesma imagem:
 *
 * ```
 * java -cp /app/app.jar com.zeny.hotel.shared.infrastructure.persistence.MigrationMain
 * ```
 *
 * Usa a mesma configuração do Flyway da aplicação ([ZenyFlywayConfiguration]). Sai com 0 quando aplicou ou não havia
 * nada pendente e com 1 quando falhou, com o erro do Flyway no log em ERROR. Recusa, antes de migrar, um dono dos
 * schemas superusuário (o banco antigo, cujo volume foi criado com o dono = `POSTGRES_USER`).
 */
object MigrationMain {
    private const val SUCCESS = 0
    private const val FAILURE = 1

    private val log: Logger = LoggerFactory.getLogger(MigrationMain::class.java)

    /** Aplica as migrações de [locations] com [settings]; devolve o código de saída. */
    @Suppress("SpreadOperator") // a API do Flyway é vararg; roda uma vez
    fun migrate(
        settings: MigrationSettings,
        locations: List<String> = listOf(ZenyFlywayConfiguration.DEFAULT_LOCATION),
    ): Int =
        try {
            val flyway =
                ZenyFlywayConfiguration
                    .apply(
                        Flyway
                            .configure(MigrationMain::class.java.classLoader)
                            .dataSource(ownerDataSource(settings))
                            .locations(*locations.toTypedArray()),
                        settings.appRole,
                    ).load()
            if (ownerIsSuperuser(flyway)) {
                log.error(
                    "O dono dos schemas (${MigrationSettings.OWNER}) é superusuário: as migrações não rodam " +
                        "com ele. Use um dono sem superusuário (docker/postgres/initdb/05-create-migration-role.sh); " +
                        "num banco criado antes dele, siga a seção \"Banco de dados\" do README.md.",
                )
                FAILURE
            } else {
                val result = flyway.migrate()
                log.info(
                    "Migrações aplicadas: {}; versão do banco: {}",
                    result.migrationsExecuted,
                    result.targetSchemaVersion ?: result.initialSchemaVersion,
                )
                SUCCESS
            }
        } catch (e: FlywayException) {
            log.error("A migração do banco falhou: {}", e.message, e)
            FAILURE
        } catch (e: SQLException) {
            log.error("A migração do banco falhou ao conferir o dono dos schemas: {}", e.message, e)
            FAILURE
        }

    @JvmStatic
    fun main(args: Array<String>) {
        logAtInfo()
        exitProcess(run(System.getenv()))
    }

    /** Lê o ambiente e migra; variável ausente → 1, com o nome dela no log. */
    private fun run(env: Map<String, String>): Int {
        val settings =
            try {
                MigrationSettings.fromEnv(env)
            } catch (e: IllegalArgumentException) {
                log.error("Configuração da migração incompleta: {}", e.message)
                return FAILURE
            }
        return migrate(settings)
    }

    /**
     * A conexão do dono dos schemas, sem o DETAIL do servidor (`logServerErrorDetail=false`, como o datasource da `api`
     * no application.yaml) na mensagem das exceções do driver: o DETAIL traz valores de linha ("Key (v)=(...) already
     * exists"), e a mensagem vai para o log do container de migração. Os outros parâmetros de `ZENY_DB_URL` valem como
     * estão; uma URL que o driver não lê é recusada sem o texto dela na mensagem (poderia trazer uma senha).
     */
    @Suppress("SwallowedException") // a mensagem do driver repete a URL; a causa não segue para o log
    private fun ownerDataSource(settings: MigrationSettings): DataSource =
        PGSimpleDataSource().apply {
            try {
                setUrl(settings.url)
            } catch (e: IllegalArgumentException) {
                throw FlywayException("${MigrationSettings.URL} não é uma URL JDBC do PostgreSQL")
            }
            user = settings.owner
            password = settings.ownerPassword
            logServerErrorDetail = false
        }

    private fun ownerIsSuperuser(flyway: Flyway): Boolean =
        flyway.configuration.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname = current_user").use { rows ->
                    rows.next() && rows.getBoolean(1)
                }
            }
        }

    /**
     * Sem o Spring, o logback fica na configuração básica, com o logger raiz em DEBUG; um `logback.xml` colidiria com o
     * do Spring Boot na `api`. O ajuste é feito aqui, só neste processo.
     */
    private fun logAtInfo() {
        (LoggerFactory.getILoggerFactory() as? LoggerContext)
            ?.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
            ?.level = Level.INFO
    }
}
