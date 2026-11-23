package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviderStatus
import com.zeny.hotel.payments.application.PaymentProviderStatusReader
import com.zeny.hotel.payments.application.ProviderRequestCounts
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.PaymentRequestMetrics
import com.zeny.hotel.payments.infrastructure.PaymentsMetrics
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Instant

/**
 * As métricas `zeny.payments.provider.*` (D10 da E01 do M7): o contador de chamadas por provedor, operação, resultado
 * e ambiente, e os gauges de configurado, último sucesso e última falha por provedor (`NaN` sem registro), lidos do
 * banco a cada raspagem; e o de pedidos ao provedor por situação (D8 da E14, `0` sem linhas). Nenhum
 * `HealthIndicator`; nenhum `WARN` sem registro.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
class PaymentsMetricsTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val provider: FakePspPaymentProvider,
    @Autowired private val context: ApplicationContext,
) : FakePspIntegrationTest() {
    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    /** O valor da série [name] com `provider="[provider]"` no texto do Prometheus. */
    private fun gauge(
        text: String,
        name: String,
        provider: String,
    ): String =
        text
            .lines()
            .single { it.startsWith("$name{") && "provider=\"$provider\"" in it }
            .substringAfterLast(' ')

    private fun scrape(): String =
        mockMvc
            .get("/actuator/prometheus")
            .andReturn()
            .response.contentAsString

    @Test
    fun `the Prometheus endpoint has the payments provider metrics`() {
        val txid = PaymentIdentifiers.newServerReference()
        FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "ATIVA", "10.00"))
        provider.charge(txid, "metrics")

        val text = scrape()

        val calls = text.lines().filter { it.startsWith("zeny_payments_provider_calls_total{") }
        calls.any {
            "provider=\"FAKE_PSP\"" in it && "operation=\"charge\"" in it && "outcome=\"SUCCESS\"" in it &&
                "environment=\"HOMOLOGATION\"" in it
        } shouldBe true
        gauge(text, "zeny_payments_provider_configured", "FAKE_PSP") shouldBe "1.0"
        gauge(text, "zeny_payments_provider_configured", "TEST_PSP") shouldBe "0.0"
        gauge(text, "zeny_payments_provider_last_success_seconds", "FAKE_PSP") shouldNotBe "NaN"
        gauge(text, "zeny_payments_provider_last_success_seconds", "TEST_PSP") shouldBe "NaN"
        gauge(text, "zeny_payments_provider_last_failure_seconds", "TEST_PSP") shouldBe "NaN"
    }

    @Test
    fun `the request counts of a provider without requests are 0 on the Prometheus endpoint`() {
        val text = scrape()

        val series =
            text
                .lines()
                .filter { it.startsWith("zeny_payments_provider_requests{") && "provider=\"TEST_ACQUIRER\"" in it }
        series.associate { it.substringAfter("status=\"").substringBefore('"') to it.substringAfterLast(' ') } shouldBe
            REQUEST_STATUSES.associateWith { "0.0" }
    }

    @Test
    fun `no payments health indicator exists`() {
        context
            .getBeansOfType(HealthIndicator::class.java)
            .keys
            .filter { it.contains("payment", ignoreCase = true) }
            .shouldBeEmpty()
    }
}

private val REQUEST_STATUSES = listOf("pending", "sent", "failed", "dismissed", "in_flight")

private val NO_REQUESTS = ProviderRequestCounts(0, 0, 0, 0, 0)

/**
 * As métricas sem banco: `NaN` sem registro e sem `WARN`, pedidos `0` sem linhas; leitura que falha dá `NaN` e loga só
 * a classe.
 */
@ExtendWith(OutputCaptureExtension::class)
class PaymentsMetricsGaugesTest {
    private val code = PaymentProviderCode("FAKE_PSP")

    private val integrated =
        IntegratedPaymentProviders(
            listOf(
                object : IntegratedPaymentProvider {
                    override val code = this@PaymentsMetricsGaugesTest.code
                    override val allowsProduction = false
                },
            ),
        )

    private fun registryWith(reader: PaymentProviderStatusReader): SimpleMeterRegistry {
        val readers = mockk<ObjectProvider<PaymentProviderStatusReader>>()
        every { readers.getObject() } returns reader
        return SimpleMeterRegistry().also { PaymentsMetrics(readers, integrated).bindTo(it) }
    }

    private fun SimpleMeterRegistry.gauge(name: String) = get(name).tag("provider", "FAKE_PSP").gauge().value()

    @Test
    fun `without any record the instants are NaN in seconds, configured is 0, and nothing is logged`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val reader = mockk<PaymentProviderStatusReader>()
        every { reader.read(code) } returns
            PaymentProviderStatus(false, false, PaymentProviderEnvironment.HOMOLOGATION, null, null, null, NO_REQUESTS)

        val registry = registryWith(reader)

        registry.gauge("zeny.payments.provider.last.success").isNaN() shouldBe true
        registry.gauge("zeny.payments.provider.last.failure").isNaN() shouldBe true
        registry.gauge("zeny.payments.provider.configured") shouldBe 0.0
        registry
            .get("zeny.payments.provider.last.success")
            .gauge()
            .id.baseUnit shouldBe "seconds"
        output.all.substring(start) shouldNotContain "WARN"
    }

    @Test
    fun `the gauges are epoch seconds read again on each scrape`() {
        val reader = mockk<PaymentProviderStatusReader>()
        val first = Instant.parse("2026-11-21T10:00:00Z")
        every { reader.read(code) } returns
            PaymentProviderStatus(true, true, PaymentProviderEnvironment.HOMOLOGATION, first, null, null, NO_REQUESTS)
        val registry = registryWith(reader)
        registry.gauge("zeny.payments.provider.last.success") shouldBe first.epochSecond.toDouble()
        registry.gauge("zeny.payments.provider.configured") shouldBe 1.0

        val second = first.plusSeconds(60)
        every { reader.read(code) } returns
            PaymentProviderStatus(
                true,
                true,
                PaymentProviderEnvironment.HOMOLOGATION,
                second,
                second,
                null,
                NO_REQUESTS,
            )

        registry.gauge("zeny.payments.provider.last.failure") shouldBe second.epochSecond.toDouble()
    }

    @Test
    fun `the request gauges carry the counts of each provider by status, read again on each scrape`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val store = mockk<PaymentProviderRequestStore>()
        every { store.countByStatus(code) } returns ProviderRequestCounts(0, 0, 0, 0, 0)
        val registry = requestRegistryWith(store)

        REQUEST_STATUSES.forEach { registry.requests(it) shouldBe 0.0 }
        output.all.substring(start) shouldNotContain "WARN"

        every { store.countByStatus(code) } returns ProviderRequestCounts(5, 4, 3, 2, 1)
        REQUEST_STATUSES.zip(listOf(5.0, 4.0, 3.0, 2.0, 1.0)).forEach { (status, value) ->
            registry.requests(status) shouldBe value
        }
    }

    @Test
    fun `a request count that fails gives NaN and logs only the exception class`(output: CapturedOutput) {
        val store = mockk<PaymentProviderRequestStore>()
        every { store.countByStatus(code) } throws IllegalStateException("senha SEGREDO-789 do banco")

        val registry = requestRegistryWith(store)

        registry.requests("pending").isNaN() shouldBe true
        output.all shouldNotContain "SEGREDO"
        output.all shouldContain "IllegalStateException"
    }

    private fun requestRegistryWith(store: PaymentProviderRequestStore): SimpleMeterRegistry {
        val stores = mockk<ObjectProvider<PaymentProviderRequestStore>>()
        every { stores.getObject() } returns store
        return SimpleMeterRegistry().also { PaymentRequestMetrics(stores, integrated).bindTo(it) }
    }

    private fun SimpleMeterRegistry.requests(status: String) =
        get("zeny.payments.provider.requests")
            .tag("provider", "FAKE_PSP")
            .tag("status", status)
            .gauge()
            .value()

    @Test
    fun `a read that fails gives NaN and logs only the exception class`(output: CapturedOutput) {
        val reader = mockk<PaymentProviderStatusReader>()
        every { reader.read(code) } throws IllegalStateException("senha SEGREDO-123 do banco")

        val registry = registryWith(reader)

        registry.gauge("zeny.payments.provider.configured").isNaN() shouldBe true
        registry.gauge("zeny.payments.provider.last.success").isNaN() shouldBe true
        output.all shouldNotContain "SEGREDO"
    }
}
