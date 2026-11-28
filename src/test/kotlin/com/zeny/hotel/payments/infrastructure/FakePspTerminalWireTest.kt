package com.zeny.hotel.payments.infrastructure

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.NewTerminalOperation
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * A capacidade de terminal do `FAKE_PSP` contra o PSP de mentira (WireMock), sem Spring (D3 da E18 do M7): o pedido
 * (`POST /v1/orders`), a consulta e a busca por referência, o mapeamento fechado da situação da order e a falha
 * fechada (`UNKNOWN_OUTCOME`) de toda resposta ambígua. O número de cartão da resposta nunca chega ao log nem ao
 * registro de integração (RNF-10).
 */
class FakePspTerminalWireTest {
    private val calls = mutableListOf<PaymentIntegrationCall>()
    private val appender = ListAppender<ILoggingEvent>()
    private val adapterLogger = LoggerFactory.getLogger(FakePspPaymentProvider::class.java) as Logger

    private val provider =
        FakePspPaymentProvider(
            {
                PaymentProviderConnection(
                    environment = PaymentProviderEnvironment.HOMOLOGATION,
                    baseUrl = URI.create(FakePspTestServer.baseUrl),
                    clientId = FakePspTestServer.CLIENT_ID,
                    clientSecret = FakePspTestServer.CLIENT_SECRET,
                    connectTimeout = Duration.ofSeconds(2),
                    readTimeout = Duration.ofSeconds(10),
                )
            },
            object : PaymentIntegrationLog {
                override fun record(call: PaymentIntegrationCall) {
                    calls += call
                }

                override fun lastSuccessAt(
                    code: PaymentProviderCode,
                    environment: PaymentProviderEnvironment,
                ): Instant? = null

                override fun lastFailure(
                    code: PaymentProviderCode,
                    environment: PaymentProviderEnvironment,
                ): PaymentProviderLastFailure? = null
            },
        )

    private val reference = PaymentIdentifiers.newServerReference()
    private val orderId = "ORD01J9ABCDEFG0123456789"
    private val terminal = "PAX_A910__SMARTPOS1234567890"
    private val correlation = "0193f7a2-1111-7000-8000-000000000001"
    private val amount = Money.of(BigDecimal("50.00"))
    private val testPan = "41111111"

    private fun operation() = NewTerminalOperation(reference, terminal, amount, correlation)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        appender.start()
        adapterLogger.addAppender(appender)
    }

    @AfterEach
    fun tearDown() {
        adapterLogger.detachAppender(appender)
    }

    @Suppress("LongParameterList")
    private fun order(
        status: String,
        paymentStatus: String? = null,
        id: String = orderId,
        externalReference: String = reference,
        terminalId: String = terminal,
        totalAmount: String = "50.00",
        paymentAmount: String = "50.00",
        paymentId: String = "PAY01J9ABCDEFG0123456",
        brand: String = "master",
        last4: String = "4321",
        authorization: String = "a1b2c3",
        approvedAt: String? = "2026-11-27T10:05:00.123Z",
    ): String {
        val payment =
            paymentStatus?.let {
                """{"id":"$paymentId","amount":"$paymentAmount","paid_amount":"$paymentAmount","status":"$it",""" +
                    """"authorization_code":"$authorization","payment_method":{"id":"$brand","type":"credit_card"},""" +
                    """"card":{"first_digits":"$testPan","last_digits":"$last4"}""" +
                    (approvedAt?.let { at -> ""","date_approved":"$at"""" }.orEmpty()) + "}"
            }
        return """{"id":"$id","type":"point","status":"$status","external_reference":"$externalReference",""" +
            """"total_amount":"$totalAmount","config":{"point":{"terminal_id":"$terminalId"}},""" +
            """"transactions":{"payments":[${payment.orEmpty()}]}}"""
    }

    private fun stubCreate(
        body: String,
        status: Int = 201,
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders"))
                .willReturn(aResponse().withStatus(status).withBody(body)),
        )
    }

    private fun stubGet(
        id: String,
        body: String,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders/$id")).willReturn(aResponse().withBody(body)),
        )
    }

    private fun stubSearch(body: String) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders?external_reference=$reference"))
                .willReturn(aResponse().withBody(body)),
        )
    }

    private fun unknown(block: () -> Any) {
        val e = shouldThrow<PaymentProviderException> { block() }
        e.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `creating sends the order with the idempotency key, the reference, the terminal and the text amount`() {
        stubCreate(order("created"))

        val status = provider.startOperation(operation())

        status.orderId shouldBe orderId
        status.state shouldBe TerminalOperationState.PENDING
        status.final shouldBe false
        status.payment.shouldBeNull()
        status.amount shouldBe amount
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders"))
                .withHeader("X-Idempotency-Key", equalTo(reference))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .withRequestBody(
                    matchingJsonPath("$.external_reference", equalTo(reference)),
                ).withRequestBody(
                    matchingJsonPath("$.config.point.terminal_id", equalTo(terminal)),
                ).withRequestBody(
                    matchingJsonPath("$.transactions.payments[0].amount", equalTo("50.00")),
                ).withRequestBody(
                    matchingJsonPath("$.type", equalTo("point")),
                ),
        )
        calls.single().operation shouldBe "startOperation"
        calls.single().outcome shouldBe "SUCCESS"
        calls.single().remoteRef shouldBe orderId
    }

    @Test
    fun `creating with an echo of another reference, terminal or amount is an unknown outcome`() {
        val other = PaymentIdentifiers.newServerReference()
        val echoes =
            listOf(
                order("created", externalReference = other),
                order("created", terminalId = "OTHER_TERMINAL"),
                order("created", totalAmount = "51.00"),
            )
        for (body in echoes) {
            FakePspTestServer.reset()
            stubCreate(body)
            withClue(body) { unknown { provider.startOperation(operation()) } }
        }
    }

    @Test
    fun `querying and searching return the status`() {
        stubGet(orderId, order("processed", "processed"))
        stubSearch("""{"data":[${order("at_terminal")}]}""")

        val queried = provider.operation(orderId, correlation)
        queried.state shouldBe TerminalOperationState.APPROVED
        queried.final shouldBe true
        val payment = queried.payment.shouldNotBeNull()
        payment.paymentId shouldBe "PAY01J9ABCDEFG0123456"
        payment.amount shouldBe amount
        payment.brand shouldBe "MASTER"
        payment.last4 shouldBe "4321"
        payment.authorizationCode shouldBe "A1B2C3"
        payment.approvedAt shouldBe Instant.parse("2026-11-27T10:05:00.123Z")
        queried.externalReference shouldBe reference
        queried.terminalRef shouldBe terminal

        val found = provider.operationsByReference(reference, correlation)
        found.single().state shouldBe TerminalOperationState.PENDING
        FakePspTestServer.server.verify(
            1,
            getRequestedFor(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders?external_reference=$reference")),
        )
    }

    @Test
    fun `searching with zero orders is an empty list and a malformed entry fails the whole answer`() {
        stubSearch("""{"data":[]}""")
        provider.operationsByReference(reference, correlation).shouldBeEmpty()

        FakePspTestServer.reset()
        stubSearch("""{"data":[${order("created")},{"id":"nope"}]}""")
        unknown { provider.operationsByReference(reference, correlation) }

        FakePspTestServer.reset()
        stubSearch("""{"data":[${order("created")},${order("created", id = "ORD02")}]}""")
        provider.operationsByReference(reference, correlation) shouldHaveSize 2
    }

    @Test
    fun `the order status maps to the closed set of states`() {
        val cases =
            listOf(
                Triple(order("created"), TerminalOperationState.PENDING, false),
                Triple(order("at_terminal"), TerminalOperationState.PENDING, false),
                Triple(order("at_terminal", "failed"), TerminalOperationState.PENDING, false),
                Triple(order("created", "rejected"), TerminalOperationState.PENDING, false),
                Triple(order("processed", "processed"), TerminalOperationState.APPROVED, true),
                Triple(order("failed"), TerminalOperationState.DECLINED, true),
                Triple(order("failed", "rejected"), TerminalOperationState.DECLINED, true),
                Triple(order("canceled"), TerminalOperationState.CANCELED, true),
                Triple(order("expired"), TerminalOperationState.CANCELED, true),
            )
        for ((body, state, final) in cases) {
            FakePspTestServer.reset()
            stubGet(orderId, body)
            val status = provider.operation(orderId, correlation)
            withClue(body) {
                status.state shouldBe state
                status.final shouldBe final
            }
        }
    }

    @Test
    fun `an approved order with an earlier rejected attempt is still approved by its single processed payment`() {
        val earlier = """{"id":"PAY01REJECTED","amount":"50.00","status":"rejected"},"""
        val body = order("processed", "processed").replace("\"payments\":[", "\"payments\":[$earlier")
        stubGet(orderId, body)

        val status = provider.operation(orderId, correlation)

        status.state shouldBe TerminalOperationState.APPROVED
        status.payment.shouldNotBeNull().paymentId shouldBe "PAY01J9ABCDEFG0123456"
        // Dois pagamentos `processed` na mesma order seguem ambíguos.
        val twice = order("processed", "processed").replace("\"payments\":[", "\"payments\":[" + paymentOf("PAY02"))
        FakePspTestServer.reset()
        stubGet(orderId, twice)
        unknown { provider.operation(orderId, correlation) }
    }

    private fun paymentOf(id: String) = """{"id":"$id","amount":"50.00","status":"processed"},"""

    @Test
    fun `an approved order with another payment that is neither rejected nor failed is an unknown outcome`() {
        listOf("in_process", "refunded", "action_required", "whatever").forEach { other ->
            val extra = """{"id":"PAY02OTHER","amount":"50.00","status":"$other"},"""
            FakePspTestServer.reset()
            stubGet(orderId, order("processed", "processed").replace("\"payments\":[", "\"payments\":[$extra"))
            withClue(other) { unknown { provider.operation(orderId, correlation) } }
        }
        val failed = """{"id":"PAY02FAILED","amount":"50.00","status":"failed"},"""
        FakePspTestServer.reset()
        stubGet(orderId, order("processed", "processed").replace("\"payments\":[", "\"payments\":[$failed"))
        provider.operation(orderId, correlation).state shouldBe TerminalOperationState.APPROVED
    }

    @Test
    fun `an unknown status or an inconsistent approval is an unknown outcome`() {
        val bodies =
            listOf(
                order("refunded", "processed"),
                order("action_required"),
                order("whatever"),
                order("processed"),
                order("processed", "failed"),
                order("at_terminal", "processed"),
                order("failed", "processed"),
                order("processed", "processed", approvedAt = null),
                order("processed", "processed", paymentAmount = "0.00"),
                order("created", id = "ord01"),
                order("created", id = "ORD4111111111111111"),
                order("processed", "processed", paymentId = "pay-1"),
                order("processed", "processed", paymentId = "4111111111111111"),
                order("created", terminalId = "terminal com espaço"),
                order("created", totalAmount = "50"),
                """{"id":"$orderId"}""",
                "not json",
            )
        for (body in bodies) {
            FakePspTestServer.reset()
            stubGet(orderId, body)
            withClue(body) { unknown { provider.operation(orderId, correlation) } }
        }
    }

    @Test
    fun `a brand, authorization or last digits outside the M3 formats are null and never break the approval`() {
        stubGet(
            orderId,
            order("processed", "processed", brand = "mastercard_01", last4 = "43", authorization = "123456789012345"),
        )
        val payment = provider.operation(orderId, correlation).payment.shouldNotBeNull()
        payment.brand.shouldBeNull()
        payment.last4.shouldBeNull()
        payment.authorizationCode.shouldBeNull()

        FakePspTestServer.reset()
        stubGet(orderId, order("processed", "processed", brand = "american_express", authorization = "ab12"))
        val normalized = provider.operation(orderId, correlation).payment.shouldNotBeNull()
        normalized.brand shouldBe "AMERICAN EXPRESS"
        normalized.authorizationCode shouldBe "AB12"
    }

    @Test
    fun `the card digits of the answer reach neither the log nor the integration record`() {
        stubGet(orderId, order("processed", "processed"))

        provider.operation(orderId, correlation)

        calls shouldHaveSize 1
        val recorded = calls.single().toString()
        recorded shouldNotContain testPan
        val logged = appender.list.joinToString("\n") { it.formattedMessage }
        logged shouldNotContain testPan
    }

    @Test
    fun `HTTP failures keep the stable classification and a write that cannot be read stays unknown`() {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders")).willReturn(aResponse().withStatus(409)),
        )
        shouldThrow<PaymentProviderException> { provider.startOperation(operation()) }.failure shouldBe
            ProviderFailure.VALIDATION

        FakePspTestServer.reset()
        stubCreate("{}")
        unknown { provider.startOperation(operation()) }
        calls.last().outcome shouldBe "UNKNOWN_OUTCOME"
    }

    private fun withFullPan(body: String) = body.replace(testPan, FULL_PAN)

    private fun assertNoFullPan(failure: Throwable?) {
        calls.forEach { it.toString() shouldNotContain FULL_PAN }
        appender.list.joinToString("\n") { it.formattedMessage } shouldNotContain FULL_PAN
        failure?.let {
            it.message.orEmpty() shouldNotContain FULL_PAN
            it.stackTraceToString() shouldNotContain FULL_PAN
        }
    }

    @Test
    fun `the full card number of the answer reaches neither the log nor the record when creating`() {
        stubCreate(withFullPan(order("processed", "processed")), 201)

        val failure = runCatching { provider.startOperation(operation()) }.exceptionOrNull()

        calls shouldHaveSize 1
        assertNoFullPan(failure)
    }

    @Test
    fun `the full card number of the answer reaches neither the log nor the record when searching`() {
        stubSearch("""{"data":[${withFullPan(order("processed", "processed"))}]}""")

        provider.operationsByReference(reference, correlation) shouldHaveSize 1

        calls shouldHaveSize 1
        assertNoFullPan(null)
    }

    @Test
    fun `the full card number of an answer that becomes UNKNOWN_OUTCOME reaches neither the log nor the record`() {
        val ambiguous = withFullPan(order("processed", "in_process"))
        stubGet(orderId, ambiguous)
        stubSearch("""{"data":[$ambiguous]}""")
        stubCreate(ambiguous, 201)

        val failures =
            listOf(
                shouldThrow<PaymentProviderException> { provider.operation(orderId, correlation) },
                shouldThrow<PaymentProviderException> { provider.operationsByReference(reference, correlation) },
                shouldThrow<PaymentProviderException> { provider.startOperation(operation()) },
            )

        failures.forEach { it.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME }
        calls shouldHaveSize 3
        calls.forEach { it.outcome shouldBe "UNKNOWN_OUTCOME" }
        failures.forEach { assertNoFullPan(it) }
    }

    @Test
    fun `an amount that is not text with two decimals is an unknown outcome in the order and in the payment`() {
        listOf("50", "50.0", "50.000", "5e1", "+50.00", "-50.00", " 50.00", "").forEach { text ->
            withClue("total '$text'") {
                stubGet(orderId, order("processed", "processed", totalAmount = text))
                unknown { provider.operation(orderId, correlation) }
            }
            withClue("pagamento '$text'") {
                stubGet(orderId, order("processed", "processed", paymentAmount = text))
                unknown { provider.operation(orderId, correlation) }
            }
        }
    }

    private companion object {
        const val FULL_PAN = "4111111111111111"
    }
}
