package com.zeny.hotel.shared.infrastructure.logging

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.pattern.MessageConverter
import ch.qos.logback.classic.pattern.ThrowableProxyConverter
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.CoreConstants
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.pattern.DynamicConverter
import com.zeny.hotel.shared.CardNumbers
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent
import org.springframework.boot.context.event.ApplicationPreparedEvent
import org.springframework.boot.json.JsonWriter
import org.springframework.boot.logging.logback.ExtendedWhitespaceThrowableProxyConverter
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer
import org.springframework.context.ApplicationEvent
import org.springframework.context.ApplicationListener
import org.springframework.core.Ordered
import java.util.function.Supplier

/**
 * Máscara de número de cartão (PAN) nos logs (RNF-10, M7 E21): só os 4 últimos dígitos saem ([CardNumbers.mask]).
 *
 * - **Saída estruturada (ECS e demais):** [CardNumberJsonMembersCustomizer], registrado em
 *   `logging.structured.json.customizer` no `application.yaml`, passa todo valor de texto do JSON (mensagem, MDC,
 *   mensagem e pilha da exceção) pela máscara.
 * - **Texto (profile `local`):** [CardNumberLogMaskingInstaller] troca os conversores de mensagem (`%m`) e de exceção
 *   (`%ex`, `%wEx`…) do padrão por [MaskedMessageConverter] e [MaskedThrowableConverter].
 */
class CardNumberJsonMembersCustomizer : StructuredLoggingJsonMembersCustomizer<Any> {
    override fun customize(members: JsonWriter.Members<Any>) {
        members.applyingValueProcessor(
            JsonWriter.ValueProcessor<Any> { path, value ->
                if (value is String && !isStructuralMember(path.toUnescapedString())) CardNumbers.mask(value) else value
            },
        )
    }

    /**
     * Os membros que não levam texto livre (rastreio, relógio, logger, processo, serviço): a máscara os deixaria
     * ilegíveis quando um id de 13 a 19 dígitos passasse no Luhn por acaso. Mensagem, MDC e exceção seguem mascarados.
     */
    private fun isStructuralMember(name: String): Boolean =
        name in STRUCTURAL_NAMES || STRUCTURAL_PREFIXES.any(name::startsWith)

    private companion object {
        val STRUCTURAL_NAMES = setOf("@timestamp", "traceId", "spanId", "ecs.version")
        val STRUCTURAL_PREFIXES = listOf("trace.", "span.", "log.", "process.", "service.")
    }
}

/** Conversor `%m` do Logback com a máscara de PAN. */
class MaskedMessageConverter : MessageConverter() {
    override fun convert(event: ILoggingEvent): String = CardNumbers.mask(super.convert(event))
}

/** Conversor de exceção (`%ex`, `%throwable`…) do Logback com a máscara de PAN, na mensagem e na pilha. */
class MaskedThrowableConverter : ThrowableProxyConverter() {
    override fun throwableProxyToString(tp: IThrowableProxy): String =
        CardNumbers.mask(super.throwableProxyToString(tp))
}

/** Conversor `%wEx` do Boot (o padrão do console) com a máscara de PAN. */
class MaskedWhitespaceThrowableConverter : ExtendedWhitespaceThrowableProxyConverter() {
    override fun throwableProxyToString(tp: IThrowableProxy): String =
        CardNumbers.mask(super.throwableProxyToString(tp))
}

/**
 * Instala os conversores mascarados no contexto do Logback. O `LoggingApplicationListener` zera o contexto ao
 * inicializar o logging (os conversores registrados antes somem) e o `logback-spring.xml` não serve (perderia a saída
 * estruturada do Boot), então o registro é feito depois, nos eventos do Boot, como listener de
 * `META-INF/spring.factories` (como o `ShedLockLogFilterInstaller`): registra as palavras no registro de padrões (de
 * fornecedores) do contexto e reinicia os encoders de padrão já criados, para que releiam os conversores.
 * Idempotente; sem Logback no classpath, não faz nada. Limitação: não cobre um appender dentro de um
 * `AsyncAppender` nem um appender criado depois da instalação sem reset do contexto; o Boot não faz nenhum dos dois
 * hoje.
 */
class CardNumberLogMaskingInstaller :
    ApplicationListener<ApplicationEvent>,
    Ordered {
    // Depois do LoggingApplicationListener (HIGHEST_PRECEDENCE + 20), que reinicializa o logging.
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun onApplicationEvent(event: ApplicationEvent) {
        if (event is ApplicationEnvironmentPreparedEvent || event is ApplicationPreparedEvent) install()
    }

    private fun install() {
        val context = LoggerFactory.getILoggerFactory() as? LoggerContext ?: return
        install(context)
    }

    companion object {
        private val MESSAGE = Supplier<DynamicConverter<*>> { MaskedMessageConverter() }
        private val THROWABLE = Supplier<DynamicConverter<*>> { MaskedThrowableConverter() }
        private val WHITESPACE_THROWABLE = Supplier<DynamicConverter<*>> { MaskedWhitespaceThrowableConverter() }

        /**
         * As palavras do padrão e o conversor de cada uma. O Boot registra os seus (`wEx`) pelo registro de
         * fornecedores do Logback, que vence o registro por nome de classe: por isso o registro é o de fornecedores.
         */
        private val RULES: Map<String, Supplier<DynamicConverter<*>>> =
            buildMap {
                for (word in listOf("m", "msg", "message")) put(word, MESSAGE)
                for (word in listOf("ex", "exception", "throwable")) put(word, THROWABLE)
                put("wEx", WHITESPACE_THROWABLE)
            }

        /** Registra as regras no [context] e reinicia os encoders de padrão, se ainda não estiverem registradas. */
        fun install(context: LoggerContext) {
            @Suppress("UNCHECKED_CAST")
            val registry =
                context.getObject(CoreConstants.PATTERN_RULE_REGISTRY_FOR_SUPPLIERS)
                    as? MutableMap<String, Supplier<DynamicConverter<*>>>
                    ?: HashMap<String, Supplier<DynamicConverter<*>>>().also {
                        context.putObject(CoreConstants.PATTERN_RULE_REGISTRY_FOR_SUPPLIERS, it)
                    }
            if (RULES.all { (word, supplier) -> registry[word] === supplier }) return
            registry.putAll(RULES)
            context.loggerList
                .flatMap { logger -> logger.iteratorForAppenders().asSequence().toList() }
                .distinct()
                .forEach { appender ->
                    val encoder = (appender as? OutputStreamAppender<*>)?.encoder
                    if (encoder is PatternLayoutEncoder && encoder.isStarted) {
                        encoder.stop()
                        encoder.start()
                    }
                }
        }
    }
}
