package com.zeny.hotel.persistence

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Qual container recebe qual credencial do banco (M8 E14), no ambiente que o Docker monta (`docker compose config`,
 * o mesmo que o `docker inspect` mostra), em cada combinação de arquivos da implantação: a `api` só com o papel da
 * aplicação; o dono dos schemas só no `migrate` e no `db` (scripts de inicialização); o superusuário do cluster
 * nunca na `api` nem no `migrate`. Cada variável obrigatória recebe um valor marcador próprio, para achar a senha
 * também sob outro nome de variável.
 */
class ComposeDatabaseCredentialsTest {
    @Test
    fun `the api container never receives the schema owner nor the superuser credentials`() {
        COMBINATIONS.forEach { files ->
            val api = environmentOf(files).getValue("api")
            withClue(files) {
                assertSoftly {
                    api.keys
                        .filter { it.startsWith("ZENY_DB_MIGRATION_") || it.startsWith("ZENY_DB_ADMIN_") }
                        .shouldBeEmpty()
                    api.keys.filter { it.startsWith("POSTGRES_") || it.startsWith("PGBACKREST_PG1_") }.shouldBeEmpty()
                    api.values shouldNotContain marker("ZENY_DB_MIGRATION_PASSWORD")
                    api.values shouldNotContain marker("ZENY_DB_ADMIN_PASSWORD")
                    api.values shouldNotContain marker("ZENY_DB_MIGRATION_USERNAME")
                    api["ZENY_DB_USERNAME"] shouldBe marker("ZENY_DB_USERNAME")
                    api["ZENY_DB_PASSWORD"] shouldBe marker("ZENY_DB_PASSWORD")
                }
            }
        }
    }

    @Test
    fun `only the migrate and db containers receive the schema owner password`() {
        COMBINATIONS.forEach { files ->
            withClue(files) {
                holdersOf(files, marker("ZENY_DB_MIGRATION_PASSWORD")) shouldBe setOf("db", "migrate")
            }
        }
    }

    @Test
    fun `the migrate container receives neither the superuser nor the application password`() {
        COMBINATIONS.forEach { files ->
            val migrate = environmentOf(files).getValue("migrate")
            withClue(files) {
                assertSoftly {
                    migrate.values shouldNotContain marker("ZENY_DB_ADMIN_PASSWORD")
                    migrate.values shouldNotContain marker("ZENY_DB_PASSWORD")
                    migrate["ZENY_DB_MIGRATION_PASSWORD"] shouldBe marker("ZENY_DB_MIGRATION_PASSWORD")
                    migrate["ZENY_DB_USERNAME"] shouldBe marker("ZENY_DB_USERNAME")
                }
            }
        }
    }

    @Test
    fun `the superuser password reaches only the db container`() {
        COMBINATIONS.forEach { files ->
            withClue(files) {
                val holders = holdersOf(files, marker("ZENY_DB_ADMIN_PASSWORD"))
                holders shouldBe setOf("db")
                holdersOf(files, marker("ZENY_DB_ADMIN_USERNAME")) shouldContain "db"
            }
        }
    }

    private fun holdersOf(
        files: List<String>,
        value: String,
    ): Set<String> = environmentOf(files).filterValues { value in it.values }.keys

    /** O ambiente de cada serviço, com todos os profiles ligados. */
    private fun environmentOf(files: List<String>): Map<String, Map<String, String>> =
        configs.getOrPut(files) {
            val config = MAPPER.readTree(compose(files))
            config.get("services").properties().associate { (name, service) ->
                name to environment(service.get("environment"))
            }
        }

    private fun environment(node: JsonNode?): Map<String, String> =
        node?.properties()?.associate { (key, value) -> key to (if (value.isNull) "" else value.asString()) }.orEmpty()

    private fun compose(files: List<String>): String {
        val env = Files.createTempFile("compose-credentials", ".env")
        val output = Files.createTempFile("compose-credentials", ".json")
        try {
            Files.writeString(env, REQUIRED.joinToString("\n", postfix = "\n") { "$it=${marker(it)}" })
            val command =
                listOf("docker", "compose", "-p", "credentials-probe", "--env-file", env.toString()) +
                    files.flatMap { listOf("-f", it) } + listOf("--profile", "*", "config", "--format", "json")
            val process =
                ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .also { builder -> builder.environment().keys.removeIf { it.startsWith("ZENY_") } }
                    .start()
            check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "docker compose config não terminou" }
            val text = Files.readString(output)
            check(process.exitValue() == 0) { "docker compose config falhou: $text" }
            return text
        } finally {
            Files.deleteIfExists(env)
            Files.deleteIfExists(output)
        }
    }

    private val configs = mutableMapOf<List<String>, Map<String, Map<String, String>>>()

    internal companion object {
        const val TIMEOUT_SECONDS = 60L
        val MAPPER: JsonMapper = JsonMapper.builder().build()

        val COMBINATIONS =
            listOf(
                listOf("docker/compose.yaml"),
                listOf("docker/compose.yaml", "docker/compose.prod.yaml"),
                listOf("docker/compose.yaml", "docker/compose.prod.yaml", "docker/prod/compose.tls-local.yaml"),
                listOf("docker/compose.yaml", "docker/backup/compose.restore.yaml"),
            )

        /** As variáveis obrigatórias (`${…:?…}`) dos arquivos de [COMBINATIONS]; as portas precisam ser números. */
        val REQUIRED =
            COMBINATIONS
                .flatten()
                .toSet()
                .flatMap {
                    Regex("""\$\{([A-Z0-9_]+):\?""").findAll(Files.readString(Path.of(it))).map { m ->
                        m.groupValues[1]
                    }
                }.toSet()

        fun marker(name: String): String = if (name.endsWith("_PORT")) "${PORTS.getValue(name)}" else "marker-$name"

        private val PORTS = mapOf("ZENY_TLS_TEST_HTTP_PORT" to 18080, "ZENY_TLS_TEST_HTTPS_PORT" to 18443)
    }
}
