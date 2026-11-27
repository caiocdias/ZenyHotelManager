package com.zeny.hotel.shared

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.OutputStreamAppender
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.logging.logback.StructuredLogEncoder
import org.springframework.core.env.Environment
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import java.io.ByteArrayOutputStream

/**
 * A máscara de PAN no ECS com o `Environment` do profile `prod` (M7 E21, Review Focus 4): o registro do customizador
 * resolvido com o profile `prod` ativo (as seções sem profile mais a do `prod`) e uma exceção com causas aninhadas.
 * Um [LoggerContext] próprio, como o `ShedLockLogFilterStructuredOutputTest`: subir a aplicação com o `prod` dependia
 * da ordem dos testes e do estado global do logging.
 */
class CardNumberLogMaskingProdTest {
    private val pan = "4111 1111 1111 1111"
    private val rawPan = "4111111111111111"
    private val buffer = ByteArrayOutputStream()
    private val context = LoggerContext()
    private val environment = prodEnvironment()

    @BeforeEach
    fun setUp() {
        val loggerContext = context
        loggerContext.mdcAdapter = LogbackMDCAdapter()
        loggerContext.putObject(Environment::class.java.name, environment)
        val encoder =
            StructuredLogEncoder().apply {
                setContext(loggerContext)
                setFormat(environment.getRequiredProperty("logging.structured.format.console"))
                start()
            }
        val appender =
            OutputStreamAppender<ILoggingEvent>().apply {
                setContext(loggerContext)
                setEncoder(encoder)
                outputStream = buffer
                start()
            }
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender)
    }

    @AfterEach
    fun tearDown() = context.stop()

    @Test
    fun `the prod environment resolves the ecs format and registers the mask customizer`() {
        environment.getRequiredProperty("logging.structured.format.console") shouldBe "ecs"
        environment.getRequiredProperty("logging.structured.json.customizer") shouldBe
            "com.zeny.hotel.shared.infrastructure.logging.CardNumberJsonMembersCustomizer"
    }

    @Test
    fun `under the prod environment the ECS log masks the message and a three level exception cause`() {
        val failure =
            IllegalStateException(
                "externa $rawPan",
                IllegalArgumentException("meio", RuntimeException("raiz $pan 123")),
            )

        context.getLogger("com.zeny.hotel.e21.Prod").error("pagamento {} falhou", pan, failure)

        val out = buffer.toString(Charsets.UTF_8)
        out shouldContain "\"ecs\":"
        out shouldContain "**** **** **** 1111"
        out shouldContain "Caused by"
        out shouldNotContain pan
        out shouldNotContain rawPan
        out shouldNotContain "4111"
    }

    private companion object {
        /** O `Environment` do profile `prod`: as seções sem profile e as de `prod` (as do `prod` vencem). */
        fun prodEnvironment(): StandardEnvironment {
            val environment = StandardEnvironment()
            environment.setActiveProfiles("prod")
            val documents = YamlPropertySourceLoader().load("application", ClassPathResource("application.yaml"))
            documents
                .filter { it.getProperty("spring.config.activate.on-profile") in listOf(null, "prod") }
                .forEach(environment.propertySources::addFirst)
            return environment
        }
    }
}
