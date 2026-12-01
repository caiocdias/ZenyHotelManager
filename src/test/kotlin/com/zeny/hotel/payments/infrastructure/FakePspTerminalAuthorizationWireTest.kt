package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.notMatching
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
import com.zeny.hotel.payments.application.TerminalCancelResult
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalOperationCancel
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * A order de pré-autorização no `FAKE_PSP` contra o PSP de mentira, sem Spring (D1 e D2 da E23 do M7):
 * `capture_mode: "manual"` só na pré-autorização, a order `action_required`/`waiting_capture` com captura manual é
 * `AUTHORIZED` (não final, com o pagamento), qualquer outra ambiguidade é `UNKNOWN_OUTCOME`, e o `first_digits` nunca é
 * lido.
 */
class FakePspTerminalAuthorizationWireTest {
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
                override fun record(call: PaymentIntegrationCall) = Unit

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

    private fun manual() = NewTerminalOperation(reference, terminal, amount, correlation, TerminalCaptureMode.MANUAL)

    private fun automatic() = NewTerminalOperation(reference, terminal, amount, correlation)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
    }

    @Suppress("LongParameterList")
    private fun order(
        status: String = "action_required",
        statusDetail: String? = "waiting_capture",
        captureMode: String? = "manual",
        payments: List<String> = listOf(payment()),
        externalReference: String = reference,
        id: String = orderId,
    ): String =
        """{"id":"$id","type":"point","status":"$status",""" +
            (statusDetail?.let { """"status_detail":"$it",""" }.orEmpty()) +
            (captureMode?.let { """"capture_mode":"$it",""" }.orEmpty()) +
            """"external_reference":"$externalReference","total_amount":"50.00",""" +
            """"config":{"point":{"terminal_id":"$terminal"}},"transactions":{"payments":[${payments.joinToString(
                ",",
            )}]}}"""

    private fun payment(
        status: String = "action_required",
        statusDetail: String? = "waiting_capture",
        id: String = "PAY01J9ABCDEFG0123456",
    ): String =
        """{"id":"$id","amount":"50.00","status":"$status",""" +
            (statusDetail?.let { """"status_detail":"$it",""" }.orEmpty()) +
            """"authorization_code":"a1b2c3","payment_method":{"id":"master","type":"credit_card"},""" +
            """"card":{"first_digits":"41111111","last_digits":"4321"},"date_approved":"2026-12-01T10:05:00.123Z"}"""

    private fun stubCreate(body: String) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders"))
                .willReturn(aResponse().withStatus(201).withBody(body)),
        )
    }

    private fun stubGet(body: String) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders/$orderId")).willReturn(aResponse().withBody(body)),
        )
    }

    private fun unknown(block: () -> Any) {
        shouldThrow<PaymentProviderException> { block() }.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `a manual capture sends capture_mode manual and reads the authorized order with the payment`() {
        stubCreate(order())

        val status = provider.startOperation(manual())

        status.state shouldBe TerminalOperationState.AUTHORIZED
        status.final shouldBe false
        status.capture shouldBe TerminalCaptureMode.MANUAL
        val payment = status.payment.shouldNotBeNull()
        payment.paymentId shouldBe "PAY01J9ABCDEFG0123456"
        payment.brand shouldBe "MASTER"
        payment.last4 shouldBe "4321"
        payment.authorizationCode shouldBe "A1B2C3"
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders"))
                .withRequestBody(matchingJsonPath("$.capture_mode", equalTo("manual"))),
        )
    }

    @Test
    fun `an automatic capture sends the sale body of the E18, without capture_mode`() {
        stubCreate(order("created", null, null, emptyList()))

        val status = provider.startOperation(automatic())

        status.state shouldBe TerminalOperationState.PENDING
        status.capture shouldBe TerminalCaptureMode.AUTOMATIC
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders"))
                .withRequestBody(notMatching(".*capture_mode.*")),
        )
    }

    @Test
    fun `a manual order still waiting for the terminal is pending`() {
        stubCreate(order("at_terminal", null, "manual", emptyList()))

        val status = provider.startOperation(manual())

        status.state shouldBe TerminalOperationState.PENDING
        status.capture shouldBe TerminalCaptureMode.MANUAL
    }

    @Test
    fun `a waiting capture order without capture_mode manual is an unknown outcome`() {
        for (mode in listOf(null, "automatic")) {
            FakePspTestServer.reset()
            stubGet(order(captureMode = mode))
            withClue("capture_mode=$mode") { unknown { provider.operation(orderId, correlation) } }
        }
    }

    @Test
    fun `action_required with another status_detail, or two payments, is an unknown outcome`() {
        val cases =
            listOf(
                order(statusDetail = "other"),
                order(statusDetail = null),
                order(payments = listOf(payment(), payment(id = "PAY02"))),
                order(payments = emptyList()),
                order(payments = listOf(payment(statusDetail = "other"))),
                order(payments = listOf(payment(status = "processed"))),
            )
        for (body in cases) {
            FakePspTestServer.reset()
            stubGet(body)
            withClue(body) { unknown { provider.operation(orderId, correlation) } }
        }
    }

    @Test
    fun `an unknown capture_mode in the answer is an unknown outcome`() {
        stubGet(order(captureMode = "whatever"))
        unknown { provider.operation(orderId, correlation) }
    }

    @Test
    fun `an echo with another capture mode than the request is an unknown outcome when creating`() {
        stubCreate(order("created", null, null, emptyList()))
        unknown { provider.startOperation(manual()) }

        FakePspTestServer.reset()
        stubCreate(order())
        unknown { provider.startOperation(automatic()) }
    }

    @Test
    fun `the first digits of the answer are never read`() {
        stubGet(order())

        val status = provider.operation(orderId, correlation)

        status.toString() shouldNotContain "41111111"
        status.payment.shouldNotBeNull().last4 shouldBe "4321"
    }

    @Test
    fun `canceling an authorized order returns the canceled order`() {
        val canceled = order("canceled", null, "manual", listOf(payment("canceled", null)))
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("${FakePspTestServer.BASE_PATH}/v1/orders/$orderId/cancel"))
                .willReturn(aResponse().withStatus(200).withBody(canceled)),
        )

        val result =
            provider.cancelOperation(
                TerminalOperationCancel(orderId, PaymentIdentifiers.newServerReference(), correlation),
            )

        val status = (result as TerminalCancelResult.Canceled).status
        status.state shouldBe TerminalOperationState.CANCELED
        status.final shouldBe true
    }
}
