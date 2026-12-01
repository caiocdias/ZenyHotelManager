package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalCancelResult
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalCaptureResult
import com.zeny.hotel.payments.application.TerminalOperationCancel
import com.zeny.hotel.payments.application.TerminalOperationCapture
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * A captura da order de pré-autorização no `FAKE_PSP` contra o PSP de mentira, sem Spring (E26 do M7): `POST
 * /v1/orders/{id}/capture` com a chave idempotente e o valor capturado no corpo; a order capturada (aprovada, captura
 * manual, valor da order o pré-autorizado e o pagamento com o capturado); o `409` como não capturável sem ler o corpo;
 * a resposta que não é a captura pedida falha fechada; nenhum dado de cartão da resposta chega ao resultado nem ao
 * registro; o cancelamento da order autorizada.
 */
class FakePspTerminalCaptureWireTest {
    private val calls = mutableListOf<PaymentIntegrationCall>()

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

    private val orderId = "ORD01J9ABCDEFG0123456789"
    private val reference = PaymentIdentifiers.newServerReference()
    private val captureId = PaymentIdentifiers.newServerReference()
    private val correlation = "0193f7a2-1111-7000-8000-000000000001"
    private val path = "${FakePspTestServer.BASE_PATH}/v1/orders/$orderId/capture"
    private val cancelPath = "${FakePspTestServer.BASE_PATH}/v1/orders/$orderId/cancel"

    private fun capture(amount: String = "300.00") =
        TerminalOperationCapture(orderId, captureId, Money.of(amount), correlation)

    @Suppress("LongParameterList") // uma coluna da order por parâmetro, com os valores válidos como padrão
    private fun order(
        status: String = "processed",
        captured: String = "300.00",
        total: String = "500.00",
        id: String = orderId,
        paymentId: String = "PAY01J9ABCDEF",
        paymentStatus: String = "processed",
        paymentDetail: String = "accredited",
        captureMode: String? = "manual",
    ) = """{"id":"$id","type":"point","status":"$status","status_detail":"$paymentDetail",""" +
        """"external_reference":"$reference","total_amount":"$total",""" +
        captureMode?.let { """"capture_mode":"$it",""" }.orEmpty() +
        """"config":{"point":{"terminal_id":"PAX_A910__SMARTPOS1234567890"}},""" +
        """"transactions":{"payments":[{"id":"$paymentId","amount":"$captured","paid_amount":"$captured",""" +
        """"status":"$paymentStatus","status_detail":"$paymentDetail",""" +
        """"payment_method":{"id":"visa"},"authorization_code":"ABC123",""" +
        """"card":{"first_digits":"41111111","last_digits":"4321"},""" +
        """"date_approved":"2026-12-01T10:05:00.123Z"}]}}"""

    private fun stub(
        status: Int,
        body: String = "",
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(path)).willReturn(aResponse().withStatus(status).withBody(body)),
        )
    }

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
    }

    @Test
    fun `a partial capture of 300 of 500 sends the key and the amount and answers the captured order`() {
        stub(200, order())

        val result = provider.captureOperation(capture("300.00"))

        val captured = result.shouldBeInstanceOf<TerminalCaptureResult.Captured>().status
        captured.state shouldBe TerminalOperationState.APPROVED
        captured.final shouldBe true
        captured.capture shouldBe TerminalCaptureMode.MANUAL
        captured.amount shouldBe Money.of("500.00")
        captured.payment?.amount shouldBe Money.of("300.00")
        captured.payment?.paymentId shouldBe "PAY01J9ABCDEF"
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(path))
                .withHeader("X-Idempotency-Key", equalTo(captureId))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .withRequestBody(equalToJson("""{"transactions":{"payments":[{"amount":"300.00"}]}}""")),
        )
        calls.single().operation shouldBe "captureOperation"
        calls.single().remoteRef shouldBe orderId
    }

    @Test
    fun `a total capture answers the captured order with the whole amount`() {
        stub(200, order(captured = "500.00"))

        val captured =
            provider
                .captureOperation(capture("500.00"))
                .shouldBeInstanceOf<TerminalCaptureResult.Captured>()
                .status

        captured.amount shouldBe Money.of("500.00")
        captured.payment?.amount shouldBe Money.of("500.00")
    }

    @Test
    fun `the same capture id twice sends the same key, so the acquirer creates no second capture`() {
        stub(200, order())

        provider.captureOperation(capture())
        provider.captureOperation(capture())

        val keys =
            FakePspTestServer.server
                .findAll(postRequestedFor(urlEqualTo(path)))
                .map { it.getHeader("X-Idempotency-Key") }
        keys shouldBe listOf(captureId, captureId)
    }

    @Test
    fun `409 is not capturable without reading the body`() {
        stub(409, "not json at all")

        provider.captureOperation(capture()) shouldBe TerminalCaptureResult.NotCapturable
        calls.single().remoteRef shouldBe orderId
    }

    @Test
    fun `another order, another captured amount, an automatic capture or another status fail closed`() {
        val unknown =
            listOf(
                order(id = "ORD01J9OTHER00000000000"),
                order(captured = "200.00"),
                order(captureMode = null),
                order(captureMode = "automatic"),
                order(status = "action_required", paymentStatus = "action_required", paymentDetail = "waiting_capture"),
                order(status = "canceled"),
                """{"data":[]}""",
                "not json",
            )
        unknown.forEach { body ->
            FakePspTestServer.reset()
            stub(200, body)
            shouldThrow<PaymentProviderException> { provider.captureOperation(capture()) }.failure shouldBe
                ProviderFailure.UNKNOWN_OUTCOME
        }

        // Só o 200 é a captura: o 201 e o 202 não são.
        listOf(201, 202).forEach { status ->
            FakePspTestServer.reset()
            stub(status, order())
            shouldThrow<PaymentProviderException> { provider.captureOperation(capture()) }.failure shouldBe
                ProviderFailure.UNKNOWN_OUTCOME
        }

        FakePspTestServer.reset()
        stub(500)
        shouldThrow<PaymentProviderException> { provider.captureOperation(capture()) }.failure shouldBe
            ProviderFailure.SERVER_ERROR
    }

    @Test
    fun `the first digits and a payment id like a card number never reach the result or the log`() {
        stub(200, order())
        val captured =
            provider
                .captureOperation(capture())
                .shouldBeInstanceOf<TerminalCaptureResult.Captured>()
                .status

        captured.toString() shouldNotContain "41111111"
        calls.toString() shouldNotContain "41111111"

        FakePspTestServer.reset()
        calls.clear()
        stub(200, order(paymentId = "4111111111111111"))
        shouldThrow<PaymentProviderException> { provider.captureOperation(capture()) }.failure shouldBe
            ProviderFailure.UNKNOWN_OUTCOME
        calls.toString() shouldNotContain "4111111111111111"
    }

    @Test
    fun `the cancel of the authorized order, in action_required with waiting_capture, answers canceled`() {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(cancelPath)).willReturn(
                aResponse().withStatus(200).withBody(
                    order(status = "canceled", paymentStatus = "canceled", paymentDetail = "canceled"),
                ),
            ),
        )

        val result =
            provider.cancelOperation(
                TerminalOperationCancel(orderId, PaymentIdentifiers.newServerReference(), correlation),
            )

        result.shouldBeInstanceOf<TerminalCancelResult.Canceled>().status.state shouldBe
            TerminalOperationState.CANCELED
    }

    @Test
    fun `a capture request with an order id like a card number, a non positive amount or a foreign id is refused`() {
        shouldThrow<IllegalArgumentException> {
            TerminalOperationCapture("ORD4111111111111111", captureId, Money.of("1.00"), correlation)
        }
        shouldThrow<IllegalArgumentException> {
            TerminalOperationCapture(orderId, "not-a-server-reference", Money.of("1.00"), correlation)
        }
        shouldThrow<IllegalArgumentException> {
            TerminalOperationCapture(orderId, captureId, Money.of("0.00"), correlation)
        }

        FakePspTestServer.server.allServeEvents
            .toList()
            .shouldBeEmpty()
    }

    @Test
    fun `an order whose payment is larger than the order amount does not exist`() {
        stubOrderQuery(order(captured = "600.00", total = "500.00"))

        shouldThrow<PaymentProviderException> { provider.operation(orderId, correlation) }.failure shouldBe
            ProviderFailure.UNKNOWN_OUTCOME
    }

    private fun stubOrderQuery(body: String) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders/$orderId")).willReturn(aResponse().withBody(body)),
        )
    }
}
