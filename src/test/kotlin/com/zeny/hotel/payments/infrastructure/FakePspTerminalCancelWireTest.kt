package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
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
import com.zeny.hotel.payments.application.TerminalOperationCancel
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * O cancelamento da order no `FAKE_PSP` contra o PSP de mentira, sem Spring (E24 do M7): `POST
 * /v1/orders/{id}/cancel` com a chave idempotente e o `x-allow-cancelable-status`; `200` e `202` com a order, `409`
 * (order já final) como `NotCancelable`, qualquer outra resposta falha fechada; id de order com cara de PAN é recusado
 * antes de chamar.
 */
class FakePspTerminalCancelWireTest {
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
    private val cancelId = PaymentIdentifiers.newServerReference()
    private val correlation = "0193f7a2-1111-7000-8000-000000000001"
    private val path = "${FakePspTestServer.BASE_PATH}/v1/orders/$orderId/cancel"

    private fun cancel() = TerminalOperationCancel(orderId, cancelId, correlation)

    private fun order(status: String) =
        """{"id":"$orderId","type":"point","status":"$status","external_reference":"$reference",""" +
            """"total_amount":"50.00","config":{"point":{"terminal_id":"PAX_A910__SMARTPOS1234567890"}},""" +
            """"transactions":{"payments":[]}}"""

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
    fun `200 is canceled and the request carries the idempotency key and the cancelable status header`() {
        stub(200, order("canceled"))

        val result = provider.cancelOperation(cancel())

        val canceled = result.shouldBeInstanceOf<TerminalCancelResult.Canceled>()
        canceled.status.state shouldBe TerminalOperationState.CANCELED
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(path))
                .withHeader("X-Idempotency-Key", equalTo(cancelId))
                .withHeader("x-allow-cancelable-status", equalTo("at_terminal"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer)),
        )
        calls.single().operation shouldBe "cancelOperation"
        calls.single().remoteRef shouldBe orderId
    }

    @Test
    fun `202 is accepted with the order still at the terminal`() {
        stub(202, order("at_terminal"))

        val result = provider.cancelOperation(cancel())

        result.shouldBeInstanceOf<TerminalCancelResult.Accepted>().status.state shouldBe TerminalOperationState.PENDING
    }

    @Test
    fun `409 is not cancelable without reading the body`() {
        stub(409, "not json at all")

        provider.cancelOperation(cancel()) shouldBe TerminalCancelResult.NotCancelable
    }

    @Test
    fun `any other status or a body that is not the order fails closed`() {
        stub(500)
        shouldThrow<PaymentProviderException> { provider.cancelOperation(cancel()) }.failure shouldBe
            ProviderFailure.SERVER_ERROR

        FakePspTestServer.reset()
        stub(200, """{"id":"ORD999","status":"canceled"}""")
        shouldThrow<PaymentProviderException> { provider.cancelOperation(cancel()) }.failure shouldBe
            ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `an order id that looks like a card number is refused before calling`() {
        shouldThrow<IllegalArgumentException> {
            TerminalOperationCancel("ORD4111111111111111", cancelId, correlation)
        }
        shouldThrow<IllegalArgumentException> {
            TerminalOperationCancel(
                orderId,
                "not-a-server-reference",
                correlation,
            )
        }

        FakePspTestServer.server.allServeEvents
            .toList()
            .shouldBeEmpty()
    }
}
