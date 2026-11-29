package com.zeny.hotel.testsupport

import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

/**
 * Um único PostgreSQL 18 (D4) para todos os testes de integração da JVM. O container sobe
 * na primeira vez que um contexto Spring o pede e é derrubado pelo Ryuk do Testcontainers
 * quando a JVM de testes termina.
 *
 * Tem os dois papéis da produção (H4): o usuário padrão do Testcontainers ([ownerUsername]) é o
 * dono dos schemas, usado pelo Flyway, e o papel da aplicação ([APP_USERNAME]) é criado pelo
 * mesmo script de inicialização do compose (`docker/postgres/initdb/`), com senha sorteada por
 * JVM. Os testes conectam com o papel da aplicação: só DML, sem DDL nem `UPDATE`/`DELETE` nas
 * tabelas append-only.
 */
object PostgresContainer {
    const val IMAGE = "postgres:18"
    const val APP_USERNAME = "zeny_app"

    private val INIT_SCRIPT = Path.of("docker", "postgres", "initdb", "10-create-app-role.sh")
    private const val EXECUTABLE = 0b111_101_101 // 0755
    private const val PASSWORD_BYTES = 18
    private const val MAX_CONNECTIONS = 400

    /** Senha do papel da aplicação, sorteada por JVM (nunca escrita no código). */
    val appPassword: String by lazy {
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(PASSWORD_BYTES).also(SecureRandom()::nextBytes),
        )
    }

    val instance: PostgreSQLContainer by lazy {
        PostgreSQLContainer(DockerImageName.parse(IMAGE))
            .withCopyFileToContainer(
                MountableFile.forHostPath(INIT_SCRIPT, EXECUTABLE),
                "/docker-entrypoint-initdb.d/${INIT_SCRIPT.fileName}",
            ).withEnv("ZENY_DB_USERNAME", APP_USERNAME)
            .withEnv("ZENY_DB_PASSWORD", appPassword)
            // Cada contexto Spring em cache mantém o seu pool do Hikari (até 10 conexões); com os
            // contextos de todas as classes de teste, o padrão de 100 conexões do PostgreSQL acaba.
            // O fsync desligado é o padrão do Testcontainers, repetido porque o comando é trocado.
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=$MAX_CONNECTIONS")
            .also { it.start() }
    }

    /** O dono dos schemas (o usuário padrão do container), só para o Flyway e para testes de privilégio. */
    val ownerUsername: String get() = instance.username
    val ownerPassword: String get() = instance.password
}

/**
 * Um segundo PostgreSQL 18, só dos testes do ponto de entrada de migração e do modo do Flyway (M8 E14), com os três
 * papéis da implantação, todos distintos e criados pelos dois scripts de inicialização do compose
 * (`docker/postgres/initdb/05-create-migration-role.sh` e `10-create-app-role.sh`):
 *
 * - o superusuário do container ([SUPERUSER], o `POSTGRES_USER`), que só prepara o banco;
 * - o dono dos schemas ([OWNER_USERNAME], `ZENY_DB_MIGRATION_USERNAME`), sem superusuário, que roda as migrações;
 * - o papel da aplicação ([PostgresContainer.APP_USERNAME], `ZENY_DB_USERNAME`), só com DML.
 *
 * As senhas são sorteadas por JVM. O banco do container ([DATABASE]) recebe os privilégios dos scripts; cada teste que
 * precisa de um banco limpo pede um a [freshDatabase].
 */
object SchemaOwnerPostgresContainer {
    const val SUPERUSER = "zeny_superuser"
    const val OWNER_USERNAME = "zeny_owner"
    const val DATABASE = "zeny"

    private val SCRIPTS =
        listOf(
            Path.of("docker", "postgres", "initdb", "05-create-migration-role.sh"),
            Path.of("docker", "postgres", "initdb", "10-create-app-role.sh"),
        )
    private const val EXECUTABLE = 0b111_101_101 // 0755
    private const val PASSWORD_BYTES = 18
    private const val DATABASE_SUFFIX = 12

    val superuserPassword: String by lazy { randomPassword() }
    val ownerPassword: String by lazy { randomPassword() }
    val appPassword: String by lazy { randomPassword() }

    val instance: PostgreSQLContainer by lazy {
        SCRIPTS
            .fold(PostgreSQLContainer(DockerImageName.parse(PostgresContainer.IMAGE))) { container, script ->
                container.withCopyFileToContainer(
                    MountableFile.forHostPath(script, EXECUTABLE),
                    "/docker-entrypoint-initdb.d/${script.fileName}",
                )
            }.withDatabaseName(DATABASE)
            .withUsername(SUPERUSER)
            .withPassword(superuserPassword)
            .withEnv("ZENY_DB_MIGRATION_USERNAME", OWNER_USERNAME)
            .withEnv("ZENY_DB_MIGRATION_PASSWORD", ownerPassword)
            .withEnv("ZENY_DB_USERNAME", PostgresContainer.APP_USERNAME)
            .withEnv("ZENY_DB_PASSWORD", appPassword)
            .also { it.start() }
    }

    /** URL JDBC de um banco [database] deste container. */
    fun urlOf(database: String): String =
        instance.jdbcUrl.substringBefore('?').substringBeforeLast('/') + "/" + database

    /**
     * Cria um banco novo, vazio, com os privilégios que os dois scripts de inicialização dão no banco do container
     * (eles rodam só uma vez, no banco do `POSTGRES_DB`; os papéis são do cluster e já existem). Devolve a URL JDBC.
     */
    fun freshDatabase(): String {
        val name = "zeny_${UUID.randomUUID().toString().replace("-", "").take(DATABASE_SUFFIX)}"
        DriverManager.getConnection(instance.jdbcUrl, SUPERUSER, superuserPassword).use { connection ->
            connection.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = urlOf(name)
        DriverManager.getConnection(url, SUPERUSER, superuserPassword).use { connection ->
            connection.createStatement().use { statement ->
                // 05-create-migration-role.sh
                statement.execute("GRANT CONNECT, CREATE, TEMPORARY ON DATABASE $name TO $OWNER_USERNAME")
                statement.execute("GRANT CREATE ON SCHEMA public TO $OWNER_USERNAME")
                // 10-create-app-role.sh
                statement.execute("REVOKE TEMPORARY ON DATABASE $name FROM PUBLIC")
                statement.execute("GRANT CONNECT ON DATABASE $name TO ${PostgresContainer.APP_USERNAME}")
                statement.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
            }
        }
        return url
    }

    private fun randomPassword(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(PASSWORD_BYTES).also(SecureRandom()::nextBytes),
        )
}

/**
 * Aponta o datasource do contexto para o container compartilhado, com o papel da aplicação, e o
 * Flyway para o mesmo banco com o dono dos schemas, migrando na partida (`zeny.flyway.mode=migrate`,
 * também nos testes com o profile `prod`, que usam o mesmo banco). As propriedades entram acima do
 * `application.yaml`. É um inicializador, e não um bean `@ServiceConnection`, porque o Spring
 * Boot para o container de um bean quando o contexto fecha, e o teste de reinício abre e fecha
 * um segundo contexto sobre o mesmo banco.
 */
class PostgresInitializer : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        val postgres = PostgresContainer.instance
        TestPropertyValues
            .of(
                "spring.datasource.url=${postgres.jdbcUrl}",
                "spring.datasource.username=${PostgresContainer.APP_USERNAME}",
                "spring.datasource.password=${PostgresContainer.appPassword}",
                "spring.flyway.user=${PostgresContainer.ownerUsername}",
                "spring.flyway.password=${PostgresContainer.ownerPassword}",
                // O contexto migra na partida, qualquer que seja o profile (o `prod` só confere, M8 E14).
                "zeny.flyway.mode=migrate",
            ).applyTo(context)
    }
}
