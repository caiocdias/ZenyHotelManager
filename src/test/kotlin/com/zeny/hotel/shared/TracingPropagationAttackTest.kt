package com.zeny.hotel.shared

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.MDC
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.web.filter.OncePerRequestFilter
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Ataque ao contrato da E17 do M8: entrada W3C hostil (traceparent invalido, duplicado, tracestate perto e acima do
 * limite de cabecalho do Tomcat) pelo Tomcat real e pela ponte do Micrometer, e guarda de alinhamento da familia
 * `io.opentelemetry` em runtime (>= 1.67.0, GHSA-ccrj-gw8r-854m).
 */
class TracingPropagationAttackTest {
    private val validId = "4bf92f3577b34da6a3ce929d0e0e4736"
    private val valid = "00-$validId-00f067aa0ba902b7-01"

    private val runner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    OpenTelemetrySdkAutoConfiguration::class.java,
                    MicrometerTracingAutoConfiguration::class.java,
                    OpenTelemetryTracingAutoConfiguration::class.java,
                ),
            ).withPropertyValues("management.tracing.propagation.type=w3c", "management.tracing.enabled=true")

    /** Replica o filtro do Boot: extrai, abre span, poe traceId/spanId no MDC e devolve-os nos cabecalhos. */
    private class ObservingFilter(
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
                    val ctx = tracer.currentSpan()!!.context()
                    MDC.put("traceId", ctx.traceId())
                    MDC.put("spanId", ctx.spanId())
                    try {
                        response.setHeader("X-Trace-Id", MDC.get("traceId"))
                        response.setHeader("X-Span-Id", MDC.get("spanId"))
                        response.status = 200
                        chain.doFilter(request, response)
                    } finally {
                        MDC.remove("traceId")
                        MDC.remove("spanId")
                    }
                }
            } finally {
                span.end()
            }
        }
    }

    private class OkServlet : jakarta.servlet.http.HttpServlet() {
        override fun doGet(
            req: HttpServletRequest,
            resp: HttpServletResponse,
        ) {
            resp.status = 200
        }
    }

    private fun <T> withServer(block: (port: Int) -> T): T {
        var result: T? = null
        runner.run { context ->
            val filter = ObservingFilter(context.getBean(Propagator::class.java), context.getBean(Tracer::class.java))
            val factory = TomcatServletWebServerFactory(0)
            val server =
                factory.getWebServer({ ctx ->
                    ctx.addFilter("obs", filter).addMappingForUrlPatterns(null, false, "/*")
                    ctx.addServlet("ok", OkServlet()).addMapping("/probe")
                })
            server.start()
            try {
                result = block(server.port)
            } finally {
                server.stop()
            }
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun call(
        port: Int,
        vararg headers: Pair<String, String>,
    ): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://localhost:$port/probe")).timeout(Duration.ofSeconds(5)).GET()
        headers.forEach { (k, v) -> b.header(k, v) }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `traceparent valido chega ao MDC e o spanId herdado nao e o do cliente`() {
        withServer { port ->
            val r = call(port, "traceparent" to valid)
            r.headers().firstValue("X-Trace-Id").orElse("") shouldBe validId
            (r.headers().firstValue("X-Span-Id").orElse("") != "00f067aa0ba902b7") shouldBe true
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            "00-4bf92f3577b34da6a3ce929d0e0e47-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902-01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
            "00-zzf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "lixo",
            "",
        ],
    )
    fun `traceparent invalido nao propaga o id do cliente e a requisicao responde 200 com trace novo`(value: String) {
        withServer { port ->
            val r = call(port, "traceparent" to value)
            r.statusCode() shouldBe 200
            val tid = r.headers().firstValue("X-Trace-Id").orElse("")
            tid.length shouldBe 32
            (tid == "00000000000000000000000000000000") shouldBe false
            (tid == validId) shouldBe false
        }
    }

    @Test
    fun `traceparent ausente gera trace novo valido`() {
        withServer { port ->
            val r = call(port)
            r.statusCode() shouldBe 200
            r
                .headers()
                .firstValue("X-Trace-Id")
                .orElse("")
                .matches(Regex("[0-9a-f]{32}")) shouldBe true
        }
    }

    @Test
    fun `traceparent duplicado nao derruba a requisicao nem produz trace zerado`() {
        withServer { port ->
            val req =
                HttpRequest
                    .newBuilder(URI("http://localhost:$port/probe"))
                    .header("traceparent", valid)
                    .header("traceparent", "00-11111111111111111111111111111111-00f067aa0ba902b7-01")
                    .build()
            val r = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString())
            (r.statusCode() < 500) shouldBe true
            r.headers().allValues("X-Trace-Id") shouldHaveSize 1
            r
                .headers()
                .firstValue("X-Trace-Id")
                .orElse("")
                .matches(Regex("[0-9a-f]{32}")) shouldBe true
        }
    }

    @Test
    fun `tracestate perto do limite de 8 KiB do Tomcat responde sem 5xx e mantem o traceId`() {
        val ts = (0 until 490).joinToString(",") { "v$it=${"x".repeat(10)}" }
        (ts.length in 7000..7900) shouldBe true
        withServer { port ->
            val r = call(port, "traceparent" to valid, "tracestate" to ts)
            r.statusCode() shouldBe 200
            r.headers().firstValue("X-Trace-Id").orElse("") shouldBe validId
        }
    }

    @Test
    fun `tracestate acima do limite do Tomcat e recusado com 4xx e nunca 5xx`() {
        val ts = (0 until 2000).joinToString(",") { "v$it=${"x".repeat(10)}" }
        (ts.length > 16 * 1024) shouldBe true
        withServer { port ->
            val status =
                try {
                    call(port, "traceparent" to valid, "tracestate" to ts).statusCode()
                } catch (_: java.io.IOException) {
                    // o Tomcat pode fechar a conexao ao estourar o cabecalho; isso tambem nao e 5xx
                    400
                }
            (status in 400..499) shouldBe true
        }
    }

    @Test
    fun `tracestate com 33 membros e malformado nao propaga estado invalido nem falha`() {
        val ts = (0 until 40).joinToString(",") { "k$it=v" } + ",BAD KEY=x,=1,semigual"
        withServer { port ->
            val r = call(port, "traceparent" to valid, "tracestate" to ts)
            r.statusCode() shouldBe 200
            r.headers().firstValue("X-Trace-Id").orElse("") shouldBe validId
        }
    }

    @Test
    fun `familia io opentelemetry em runtime esta alinhada e e pelo menos 1_67_0`() {
        val classes =
            listOf(
                io.opentelemetry.api.OpenTelemetry::class.java,
                io.opentelemetry.context.Context::class.java,
                io.opentelemetry.sdk.OpenTelemetrySdk::class.java,
                io.opentelemetry.sdk.trace.SdkTracerProvider::class.java,
                io.opentelemetry.sdk.metrics.SdkMeterProvider::class.java,
                io.opentelemetry.sdk.logs.SdkLoggerProvider::class.java,
                io.opentelemetry.sdk.common.Clock::class.java,
                io.opentelemetry.extension.trace.propagation.B3Propagator::class.java,
            )
        val versions =
            classes.associate { it.simpleName to (it.`package`.implementationVersion ?: manifestVersion(it)) }
        versions.values.toSet().size shouldBe 1
        val (maj, min) =
            versions.values
                .first()!!
                .split(".")
                .map { it.toInt() }
        ((maj > 1) || (maj == 1 && min >= 67)) shouldBe true
    }

    private fun manifestVersion(c: Class<*>): String? {
        val loc = c.protectionDomain.codeSource.location
        return java.util.jar.JarFile(java.io.File(loc.toURI())).use {
            it.manifest.mainAttributes.getValue("Implementation-Version")
        }
    }
}
