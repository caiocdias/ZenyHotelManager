package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.NewTerminalRefund
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalRefund
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * O reembolso total da order no `FAKE_PSP` contra o PSP de mentira, sem Spring (E24 do M7): `POST
 * /v1/orders/{id}/refund` com a chave idempotente e corpo vazio; a resposta com o único reembolso do valor pedido; o
 * `409` como não feito sem id e sem ler o corpo; a consulta da order `refunded` e os reembolsos de
 * `transactions.refunds[]` (um só; mais de um, ou fora do formato, falha fechada); o id com cara de PAN recusado.
 */
class FakePspTerminalRefundWireTest {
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
    private val refundId = PaymentIdentifiers.newServerReference()
    private val correlation = "0193f7a2-1111-7000-8000-000000000001"
    private val path = "${FakePspTestServer.BASE_PATH}/v1/orders/$orderId/refund"
    private val orderPath = "${FakePspTestServer.BASE_PATH}/v1/orders/$orderId"

    private fun refund(amount: String = "50.00") = NewTerminalRefund(orderId, refundId, Money.of(amount), correlation)

    private fun payment(status: String = "processed") =
        """{"id":"PAY01J9ABCDEF","amount":"50.00","paid_amount":"50.00","status":"$status",""" +
            """"card":{"first_digits":"4111111111111111","last_digits":"4321"},""" +
            """"date_approved":"2026-11-27T10:05:00.123Z"}"""

    private fun refundItem(
        id: String = "REF01J9ABCDEF",
        status: String = "processed",
        amount: String = "50.00",
    ) = """{"id":"$id","transaction_id":"PAY01J9ABCDEF","amount":"$amount","status":"$status"}"""

    private fun order(
        status: String,
        vararg refunds: String,
        paymentStatus: String = "processed",
    ) = """{"id":"$orderId","type":"point","status":"$status","external_reference":"$reference",""" +
        """"total_amount":"50.00","config":{"point":{"terminal_id":"PAX_A910__SMARTPOS1234567890"}},""" +
        """"transactions":{"payments":[${payment(paymentStatus)}],"refunds":[${refunds.joinToString(",")}]}}"""

    private fun stub(
        status: Int,
        body: String = "",
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(path)).willReturn(aResponse().withStatus(status).withBody(body)),
        )
    }

    private fun stubOrder(body: String) {
        FakePspTestServer.server.stubFor(get(urlEqualTo(orderPath)).willReturn(aResponse().withBody(body)))
    }

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
    }

    @Test
    fun `201 with the refund in process is the refund, with the idempotency key and an empty body`() {
        stub(201, order("processed", refundItem(status = "in_process")))

        val result = provider.refundOperation(refund())

        result shouldBe TerminalRefund("REF01J9ABCDEF", Money.of("50.00"), ProviderRefundState.PROCESSING)
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(path))
                .withHeader("X-Idempotency-Key", equalTo(refundId))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer)),
        )
        FakePspTestServer.server
            .findAll(postRequestedFor(urlEqualTo(path)))
            .single()
            .bodyAsString shouldBe ""
        calls.single().operation shouldBe "refundOperation"
        calls.single().remoteRef shouldBe "REF01J9ABCDEF"
    }

    @Test
    fun `201 with the order refunded is the refund done`() {
        stub(201, order("refunded", refundItem(), paymentStatus = "refunded"))

        provider.refundOperation(refund()).state shouldBe ProviderRefundState.REFUNDED
    }

    @Test
    fun `409 is not done without an id and without reading the body`() {
        stub(409, "not json at all")

        provider.refundOperation(refund()) shouldBe
            TerminalRefund(null, Money.of("50.00"), ProviderRefundState.NOT_DONE)
    }

    @Test
    fun `another status, no refund, two refunds or another amount fail closed`() {
        val unknown =
            listOf(
                order("processed"),
                order("processed", refundItem(status = "in_process"), refundItem(id = "REF2", status = "in_process")),
                order("processed", refundItem(status = "in_process", amount = "40.00")),
                order("processed", refundItem(status = "something")),
            )
        unknown.forEach { body ->
            FakePspTestServer.reset()
            stub(201, body)
            shouldThrow<PaymentProviderException> { provider.refundOperation(refund()) }.failure shouldBe
                ProviderFailure.UNKNOWN_OUTCOME
        }

        FakePspTestServer.reset()
        stub(500)
        shouldThrow<PaymentProviderException> { provider.refundOperation(refund()) }.failure shouldBe
            ProviderFailure.SERVER_ERROR
    }

    @Test
    fun `the order query maps refunded and the single refund of the order`() {
        stubOrder(order("refunded", refundItem(), paymentStatus = "refunded"))
        val refunded = provider.operation(orderId, correlation)
        refunded.state shouldBe TerminalOperationState.REFUNDED
        refunded.final shouldBe true
        refunded.payment?.paymentId shouldBe "PAY01J9ABCDEF"
        refunded.refund shouldBe TerminalRefund("REF01J9ABCDEF", Money.of("50.00"), ProviderRefundState.REFUNDED)
        refunded.toString() shouldNotContain "4111111111111111"

        FakePspTestServer.reset()
        stubOrder(order("processed", refundItem(status = "rejected")))
        val refused = provider.operation(orderId, correlation)
        refused.state shouldBe TerminalOperationState.APPROVED
        refused.refund?.state shouldBe ProviderRefundState.NOT_DONE

        FakePspTestServer.reset()
        stubOrder(order("processed"))
        provider.operation(orderId, correlation).refund shouldBe null
    }

    @Test
    fun `a refunded order with zero or two refunds, a partial refund or a refund id like a card number fails closed`() {
        val unknown =
            listOf(
                order("refunded"),
                order("refunded", refundItem(), refundItem(id = "REF2")),
                order("refunded", refundItem(amount = "20.00")),
                order("refunded", refundItem(status = "in_process")),
                order("processed", refundItem(id = "4111111111111111", status = "in_process")),
                order("processed", refundItem(id = "REF with space", status = "in_process")),
            )
        unknown.forEach { body ->
            FakePspTestServer.reset()
            stubOrder(body)
            shouldThrow<PaymentProviderException> { provider.operation(orderId, correlation) }.failure shouldBe
                ProviderFailure.UNKNOWN_OUTCOME
        }
    }

    @Test
    fun `a refund request with an order id like a card number or a refund id not from the server is refused`() {
        shouldThrow<IllegalArgumentException> {
            NewTerminalRefund("ORD4111111111111111", refundId, Money.of("50.00"), correlation)
        }
        shouldThrow<IllegalArgumentException> {
            NewTerminalRefund(orderId, "not-a-server-reference", Money.of("50.00"), correlation)
        }
        shouldThrow<IllegalArgumentException> {
            TerminalRefund("4111111111111111", Money.of("50.00"), ProviderRefundState.REFUNDED)
        }
        shouldThrow<IllegalArgumentException> { TerminalRefund(null, Money.of("50.00"), ProviderRefundState.REFUNDED) }

        FakePspTestServer.server.allServeEvents
            .toList()
            .shouldBeEmpty()
    }
}
