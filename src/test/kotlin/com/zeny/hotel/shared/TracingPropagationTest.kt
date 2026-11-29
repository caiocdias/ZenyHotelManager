package com.zeny.hotel.shared

import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Duration

/**
 * Propagação W3C pela ponte OpenTelemetry do Micrometer (M8 E17): o `traceparent` da requisição vira o traceId do
 * span corrente e um `tracestate` hostil (8 KiB de membros malformados, ou de espaços e tabs sem vírgula depois, o
 * vetor descrito no GHSA-ccrj-gw8r-854m) não derruba nem trava a requisição. Contexto mínimo de tracing (sem banco),
 * com a mesma propriedade de propagação do `application.yaml`. Não provado vermelho na 1.62.0: o Gradle recusa o
 * grafo antigo pela verificação de checksums, então este teste NÃO é a guarda do GHSA; a guarda de regressão é a
 * guarda de versão do `TracingPropagationAttackTest`.
 */
class TracingPropagationTest {
    private val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
    private val traceparent = "00-$traceId-00f067aa0ba902b7-01"

    private val runner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    OpenTelemetrySdkAutoConfiguration::class.java,
                    MicrometerTracingAutoConfiguration::class.java,
                    OpenTelemetryTracingAutoConfiguration::class.java,
                ),
            ).withPropertyValues("management.tracing.propagation.type=w3c", "management.tracing.enabled=true")

    @RestController
    class ProbeController {
        @Suppress("FunctionOnlyReturningConstant")
        @GetMapping("/probe")
        fun probe(): String = "ok"
    }

    /** Estende o contexto do `traceparent` e expõe o traceId do span corrente, como o filtro de observação do Boot. */
    private class TraceContextFilter(
        private val propagator: Propagator,
        private val tracer: Tracer,
    ) : OncePerRequestFilter() {
        override fun doFilterInternal(
            request: HttpServletRequest,
            response: HttpServletResponse,
            chain: FilterChain,
        ) {
            val span = propagator.extract(request) { r, key -> r.getHeader(key) }.name("probe").start()
            try {
                tracer.withSpan(span).use {
                    response.setHeader("X-Current-Trace-Id", tracer.currentSpan()?.context()?.traceId())
                    chain.doFilter(request, response)
                }
            } finally {
                span.end()
            }
        }
    }

    @Test
    fun `traceparent da requisicao chega ao span corrente`() {
        runner.run { context ->
            val mvc =
                MockMvcBuilders
                    .standaloneSetup(ProbeController())
                    .addFilters<StandaloneMockMvcBuilder>(
                        TraceContextFilter(
                            context.getBean(Propagator::class.java),
                            context.getBean(Tracer::class.java),
                        ),
                    ).build()

            val response = mvc.perform(get("/probe").header("traceparent", traceparent)).andReturn().response

            response.status shouldBe 200
            response.getHeader("X-Current-Trace-Id") shouldBe traceId
        }
    }

    @Test
    fun `tracestate hostil de 8 KiB nao derruba a requisicao nem demora e mantem o traceId`() {
        survivesHostileTraceState(hostileTraceState())
    }

    @Test
    fun `tracestate com sequencia longa de espacos e tabs sem virgula depois mantem o traceId`() {
        survivesHostileTraceState("k=v" + " \t".repeat(4 * 1024 - 2) + "x")
    }

    private fun survivesHostileTraceState(hostile: String) {
        hostile.length shouldBeGreaterThanOrEqualTo 8 * 1024
        runner.run { context ->
            val propagator = context.getBean(Propagator::class.java)
            val tracer = context.getBean(Tracer::class.java)
            val mvc =
                MockMvcBuilders
                    .standaloneSetup(ProbeController())
                    .addFilters<StandaloneMockMvcBuilder>(
                        TraceContextFilter(propagator, tracer),
                    ).build()

            val response =
                assertTimeoutPreemptively(
                    Duration.ofSeconds(1),
                    ThrowingSupplier {
                        mvc
                            .perform(get("/probe").header("traceparent", traceparent).header("tracestate", hostile))
                            .andReturn()
                            .response
                    },
                )
            response.status shouldBeLessThan 500
            response.getHeader("X-Current-Trace-Id") shouldBe traceId

            val extracted =
                assertTimeoutPreemptively(
                    Duration.ofSeconds(1),
                    ThrowingSupplier {
                        val headers = mapOf("traceparent" to traceparent, "tracestate" to hostile)
                        propagator.extract(headers) { carrier, key -> carrier[key] }.start()
                    },
                )
            try {
                extracted.context().traceId() shouldBe traceId
            } finally {
                extracted.end()
            }
        }
    }

    /** Muitos membros, vários malformados (sem `=`, chave maiúscula, vazios, valor com vírgula e espaços). */
    private fun hostileTraceState(): String {
        val members = mutableListOf<String>()
        var i = 0
        while (members.joinToString(",").length < 8 * 1024) {
            members +=
                when (i % 5) {
                    0 -> "vendor$i=value$i"
                    1 -> "semigual$i"
                    2 -> "BAD KEY$i=x"
                    3 -> "=$i"
                    else -> "k$i=${"v".repeat(40)} ;"
                }
            i++
        }
        return members.joinToString(",")
    }
}
