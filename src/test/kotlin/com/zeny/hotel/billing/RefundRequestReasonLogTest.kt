package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.infrastructure.RefundChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.LimitValue
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O motivo do reembolso (texto livre) nunca vai ao log (Riscos da E17 do M7): um marcador no motivo percorre o pedido
 * aceito e os recusados (valor acima do reembolsável, provedor não configurado, motivo longo demais), o envio que falha
 * (provedor fora do ar), a confirmação, a recusa, o "a alocar" com a alocação e a anomalia do ouvinte (valor diferente
 * do pedido); nenhuma linha de log, de nenhum nível, o contém.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class RefundRequestReasonLogTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired receiptListener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, receiptListener)
    private val results = RefundResultFixtures(RefundRequestFixtures(iam, jdbc, receipts), jdbc, provider, listeners)
    private val refunds get() = results.refunds
    private val billing get() = results.billing
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    @Suppress("LongMethod") // um caminho por trecho, um só log no fim
    fun `the free text reason never reaches the log in any path of the request`(output: CapturedOutput) {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val other = refunds.manager()

        // Pedido aceito e confirmado.
        val accepted = ask(folio, payment, "10.00", manager)
        results.confirmByProvider(accepted) shouldBe "COMPLETED"
        // Recusas do pedido: acima do reembolsável, motivo longo demais, provedor não configurado.
        refunds.request(folio, payment, "150.01", manager.auth, reason = MARKER).let {
            with(billing) { it.problem(422, "REFUND_EXCEEDS_REFUNDABLE") }
        }
        refunds.request(folio, payment, "1.00", manager.auth, reason = MARKER + "x".repeat(200)).status shouldBe 400
        jdbc.resetFakePspSettings()
        refunds.request(folio, payment, "1.00", manager.auth, reason = MARKER).let {
            with(billing) { it.problem(422, "PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED") }
        }
        iam.enableFakePsp()
        // Envio que falha: o provedor fora do ar, o pedido criado com o envio pendente.
        FakePspTestServer.server.resetMappings()
        FakePspTestServer.stubAny(SERVICE_UNAVAILABLE)
        refunds.request(folio, payment, "5.00", manager.auth, reason = MARKER).status shouldBe 201
        FakePspTestServer.server.resetMappings()
        refunds.stubRefundAny()
        // Recusa do provedor.
        results.refuseByProvider(ask(folio, payment, "20.00", manager)) shouldBe "COMPLETED"
        // "A alocar" e alocação.
        val parked = ask(folio, payment, "30.00", manager)
        results.closeShift(results.row(parked).shiftId, manager.auth).status shouldBe 200
        results.confirmByProvider(parked) shouldBe "COMPLETED"
        results.row(parked).status shouldBe "UNALLOCATED"
        results.allocate(folio, parked, other.auth).status shouldBe 200
        // Anomalia do ouvinte: confirmação com valor diferente do pedido.
        val anomalous = ask(folio, payment, "15.00", other)
        runCatching { results.listeners.on(results.refundedEventOf(anomalous, "1.00")) }.isFailure shouldBe true

        // A captura funciona: a falha do envio (503) foi ao log do provedor, sem o motivo.
        output.all shouldContain "FakePspPaymentProvider"
        withClue("o log capturado não pode levar o motivo") { output.all shouldNotContain MARKER }
        output.all shouldNotContain "Hóspede desistiu"
    }

    private fun ask(
        folio: UUID,
        payment: UUID,
        amount: String,
        who: RefundRequestFixtures.Requester,
    ): UUID {
        val response = refunds.request(folio, payment, amount, who.auth, reason = MARKER)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        return with(billing) { response.expect(201).uuid("id") }
    }

    private companion object {
        const val MARKER = "Motivo-Log-7731"
        const val SERVICE_UNAVAILABLE = 503
    }
}
