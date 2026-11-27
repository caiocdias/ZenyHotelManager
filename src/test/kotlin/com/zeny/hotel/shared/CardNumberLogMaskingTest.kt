package com.zeny.hotel.shared

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.OutputStreamAppender
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.logging.logback.StructuredLogEncoder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import java.io.ByteArrayOutputStream

/**
 * A máscara de número de cartão nos logs (M7 E21, D3, RNF-10).
 *
 * ECS: um [LoggerContext] próprio com o `StructuredLogEncoder` do Boot e o `Environment` montado com o
 * `application.yaml` **da aplicação** (as seções sem profile): o registro do customizador é o que a aplicação usa,
 * não um fixado aqui.
 * Texto: a aplicação sobe de verdade (`SpringApplication` sem web) e o log sai pelo logging real, depois do
 * `LoggingApplicationListener`.
 */
@ExtendWith(OutputCaptureExtension::class)
class CardNumberLogMaskingTest {
    private val pan = "4111 1111 1111 1111"
    private val rawPan = "4111111111111111"
    private val buffer = ByteArrayOutputStream()
    private val context = LoggerContext()

    @BeforeEach
    fun setUp() {
        // Um alias: dentro do `apply` dos encoders, `context` seria a propriedade do próprio encoder.
        val loggerContext = context
        loggerContext.mdcAdapter = LogbackMDCAdapter()
        loggerContext.putObject(Environment::class.java.name, applicationYamlEnvironment())
        val encoder =
            StructuredLogEncoder().apply {
                setContext(loggerContext)
                setFormat("ecs")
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

    private fun output() = buffer.toString(Charsets.UTF_8)

    @Test
    fun `the ECS output masks a card number in the formatted message`() {
        context.getLogger("com.zeny.hotel.e21.Ecs").info("pagamento com cartao {} aprovado", pan)

        output() shouldContain "pagamento com cartao **** **** **** 1111 aprovado"
        output() shouldNotContain pan
        output() shouldNotContain "4111"
    }

    @Test
    fun `the ECS output masks a card number in an MDC member`() {
        context.mdcAdapter.put("referencia", rawPan)

        context.getLogger("com.zeny.hotel.e21.Ecs").info("com contexto")

        output() shouldContain "\"referencia\":\"************1111\""
        output() shouldNotContain rawPan
    }

    @Test
    fun `the ECS output masks a card number in the exception message and in the stack trace`() {
        val failure = IllegalStateException("recusado: $rawPan", IllegalArgumentException("causa $pan"))

        context.getLogger("com.zeny.hotel.e21.Ecs").error("falhou", failure)

        output() shouldContain "************1111"
        output() shouldContain "\"error\":"
        output() shouldContain "stack_trace"
        output() shouldNotContain rawPan
        output() shouldNotContain "4111"
    }

    @Test
    fun `the ECS output never masks the trace, the logger, the timestamp and the process members`() {
        // Números que passariam no Luhn: se o processador os mascarasse, o teste veria os asteriscos.
        context.mdcAdapter.put("traceId", rawPan)
        context.mdcAdapter.put("spanId", rawPan)
        context.mdcAdapter.put("referencia", rawPan)
        val loggerName = "l4111111111111111"

        context.getLogger(loggerName).info("mensagem")

        output() shouldContain "\"logger\":\"$loggerName\""
        output() shouldContain "\"traceId\":\"$rawPan\""
        output() shouldContain "\"spanId\":\"$rawPan\""
        output() shouldContain "\"referencia\":\"************1111\""
    }

    @Test
    fun `the ECS output leaves a pix end to end id and the plain fields readable`() {
        val endToEnd = "E00038166202611261230a1b2c3d4e5f"

        context.getLogger("com.zeny.hotel.e21.Ecs").info("pix {}", endToEnd)

        output() shouldContain endToEnd
        output() shouldContain "\"logger\":\"com.zeny.hotel.e21.Ecs\""
    }

    @Test
    fun `the text output of the running application masks the message and the exception`(output: CapturedOutput) {
        SpringApplicationBuilder(EmptyConfiguration::class.java)
            .web(WebApplicationType.NONE)
            .run()
            .use {
                val log = LoggerFactory.getLogger("com.zeny.hotel.e21.Text")
                log.warn("pagamento com cartao {} aprovado", pan)
                log.error("falhou", IllegalStateException("recusado: $rawPan"))
            }

        output.all shouldContain "pagamento com cartao **** **** **** 1111 aprovado"
        output.all shouldContain "java.lang.IllegalStateException: recusado: ************1111"
        output.all shouldNotContain pan
        output.all shouldNotContain rawPan
    }

    @Configuration(proxyBeanMethods = false)
    class EmptyConfiguration

    private companion object {
        /** O `Environment` com o `application.yaml` da aplicação, só as seções sem profile (a padrão). */
        fun applicationYamlEnvironment(): StandardEnvironment {
            val environment = StandardEnvironment()
            YamlPropertySourceLoader()
                .load("application", ClassPathResource("application.yaml"))
                .filterNot { it.containsProperty("spring.config.activate.on-profile") }
                .forEach(environment.propertySources::addLast)
            return environment
        }
    }
}
