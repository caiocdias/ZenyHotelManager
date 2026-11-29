package com.zeny.hotel.persistence

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * O override de produção passa o modo do expurgo dos dados sensíveis da FNRH à `api` com o padrão `SIMULATE` (M8 E16,
 * D-E16-7), no ambiente que o Docker monta (`docker compose config`): sem a variável no `docker/.env`, `SIMULATE`; com
 * ela, o valor do host. A composição de desenvolvimento não a traz (o `local` já purga e o `prod` da base é o do yaml).
 */
class ComposeProductionPurgeModeTest {
    @Test
    fun `the production override passes the purge mode defaulting to SIMULATE`() {
        apiEnvironment(PROD, emptyMap())["ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE"] shouldBe "SIMULATE"
    }

    @Test
    fun `the production override passes the value set in the host env file`() {
        apiEnvironment(PROD, mapOf("ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE" to "PURGE"))[
            "ZENY_GUESTS_SENSITIVE_DATA_PURGE_MODE",
        ] shouldBe "PURGE"
    }

    private fun apiEnvironment(
        files: List<String>,
        extra: Map<String, String>,
    ): Map<String, String> {
        val env = Files.createTempFile("compose-purge-mode", ".env")
        val output = Files.createTempFile("compose-purge-mode", ".json")
        try {
            val values =
                ComposeDatabaseCredentialsTest.REQUIRED.associateWith {
                    ComposeDatabaseCredentialsTest.marker(
                        it,
                    )
                }
            Files.writeString(
                env,
                (values + extra).entries.joinToString("\n", postfix = "\n") { "${it.key}=${it.value}" },
            )
            val command =
                listOf("docker", "compose", "-p", "purge-mode-probe", "--env-file", env.toString()) +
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
            return MAPPER
                .readTree(text)
                .get("services")
                .get("api")
                .get("environment")
                .properties()
                .associate { (key, value) -> key to (if (value.isNull) "" else value.asString()) }
        } finally {
            Files.deleteIfExists(env)
            Files.deleteIfExists(output)
        }
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        val PROD = listOf("docker/compose.yaml", "docker/compose.prod.yaml")
        val MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}
