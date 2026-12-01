package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.TERMINAL
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.sql.Timestamp
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O pedido da captura da pré-autorização Smart POS pelo `PaymentRequestSender` contra o `FAKE_PSP` no WireMock (D3 da
 * E26 do M7): o envio leva a order do pedido de início e o valor da intenção de captura; o `409` com a nossa captura na
 * order é enviado sem segunda escrita, e sem ela é falha definitiva; a conciliação acha a captura, reenvia com a mesma
 * chave só se a order segue autorizada e a captura ainda cabe, e nunca reenvia depois do vencimento da intenção, de a
 * pré-autorização ficar segura ou de a liberação ser pedida.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList") // os beans do envio e do apoio
class TerminalCaptureRequestHandlerTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
) : FakePspIntegrationTest() {
    private val support = TerminalAuthorizationTestSupport(payments, jdbc)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    /** A pré-autorização `AUTHORIZED` de 500,00 e a captura de [amount] pedida: a intenção e o pedido, gravados. */
    private class Capture(
        val authorization: CardAuthorizationId,
        val orderId: String,
        val paymentId: String,
        val reference: String,
        val intentId: UUID,
        val requestId: UUID,
        val captureReference: String,
    )

    private fun capture(amount: String = "300.00"): Capture {
        val sent = support.sent(amount = TOTAL)
        val paymentId = newPaymentId()
        support.stubOrder(
            sent.orderId,
            authorizedOrder(
                sent.reference,
                sent.orderId,
                amount = TOTAL,
                payment = authorizedPayment(paymentId, amount = TOTAL),
            ),
        )
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Confirmed
        val captureReference = PaymentIdentifiers.newServerReference()
        val intentId = UuidV7.generate()
        val requestId = UuidV7.generate()
        val now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS))
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, expires_at, version, card_authorization_id)
                SELECT :id, 'test.deposit', target_type, target_id, CAST(:amount AS numeric), 'FAKE_PSP', 'PENDING',
                    :reference, :now, :expires, 0, id
                FROM payments.card_authorization WHERE id = :authorization
                """.trimIndent(),
            ).param("id", intentId)
            .param("amount", amount)
            .param("reference", captureReference)
            .param("now", now)
            .param("expires", Timestamp.from(now.toInstant().plus(INTENT_VALIDITY)))
            .param("authorization", sent.id.value)
            .update() shouldBe 1
        jdbc
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, payment_intent_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, 'CAPTURE_TERMINAL_AUTHORIZATION', 'FAKE_PSP', :intent, :reference, 'PENDING', 0, :now,
                    false, :now, :now, 0)
                """.trimIndent(),
            ).param("id", requestId)
            .param("intent", intentId)
            .param("reference", captureReference)
            .param("now", now)
            .update() shouldBe 1
        return Capture(sent.id, sent.orderId, paymentId, sent.reference, intentId, requestId, captureReference)
    }

    private fun Capture.capturedOrder(
        captured: String = "300.00",
        paymentId: String = this.paymentId,
    ) = """{"id":"$orderId","type":"point","status":"processed","external_reference":"$reference",""" +
        """"total_amount":"$TOTAL","capture_mode":"manual",""" +
        """"config":{"point":{"terminal_id":"$TERMINAL"}},"transactions":{"payments":[{"id":"$paymentId",""" +
        """"amount":"$captured","status":"processed","status_detail":"accredited",""" +
        """"authorization_code":"a1b2c3","payment_method":{"id":"master"},""" +
        """"card":{"first_digits":"$TEST_PAN","last_digits":"4321"},""" +
        """"date_approved":"2026-12-01T10:05:00.000Z"}]}}"""

    private fun Capture.stubCapture(
        status: Int,
        body: String = "",
        delayMs: Int = 0,
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("$ORDERS/$orderId/capture")).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .withFixedDelay(delayMs),
            ),
        )
    }

    private fun Capture.captures() =
        FakePspTestServer.server.findAll(postRequestedFor(urlEqualTo("$ORDERS/$orderId/capture")))

    private fun Capture.request() = requestStore.find(requestId)!!

    /** Devido já, na precisão do banco: o relógio parado tem nanos, e o banco arredondaria para cima (não devido). */
    private fun Capture.queue() {
        jdbc
            .sql("UPDATE payments.provider_request SET next_attempt_at = :now WHERE id = :id")
            .param("now", Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)))
            .param("id", requestId)
            .update()
    }

    @Test
    fun `send captures the order of the start request with the amount of the intent and the request key`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder())

        sender.send(capture.requestId) shouldBe RequestSendOutcome.Sent(capture.orderId)

        capture.request().remoteRef shouldBe capture.orderId
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo("$ORDERS/${capture.orderId}/capture"))
                .withHeader("X-Idempotency-Key", equalTo(capture.captureReference))
                .withRequestBody(equalToJson("""{"transactions":{"payments":[{"amount":"300.00"}]}}""")),
        )
    }

    @Test
    fun `a capture answered with another payment or another amount is not recorded as sent`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder(paymentId = newPaymentId()))

        val outcome = sender.send(capture.requestId)

        (outcome is RequestSendOutcome.Retrying) shouldBe true
        capture.request().inFlight shouldBe true
        capture.request().remoteRef shouldBe null
    }

    @Test
    fun `409 with the order already captured by us is sent without a second write`() {
        val capture = capture("300.00")
        capture.stubCapture(409)
        support.stubOrder(capture.orderId, capture.capturedOrder())

        sender.send(capture.requestId) shouldBe RequestSendOutcome.Sent(capture.orderId)

        capture.captures().size shouldBe 1
        capture.request().remoteRef shouldBe capture.orderId
    }

    @Test
    fun `409 without our capture on the order fails the request for good`() {
        val capture = capture("300.00")
        capture.stubCapture(409)
        support.stubOrder(capture.orderId, capture.capturedOrder(captured = "200.00"))

        sender.send(capture.requestId) shouldBe RequestSendOutcome.Failed("TERMINAL_ORDER_NOT_CAPTURABLE")

        val request = capture.request()
        request.lastFailure shouldBe "TERMINAL_ORDER_NOT_CAPTURABLE"
        request.inFlight shouldBe false
        capture.captures().size shouldBe 1
    }

    @Test
    fun `a read timeout followed by the captured order records sent and never posts the capture again`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder(), delayMs = SLOW_MS)
        (sender.send(capture.requestId) is RequestSendOutcome.Retrying) shouldBe true
        capture.request().inFlight shouldBe true

        FakePspTestServer.server.resetRequests()
        support.stubOrder(capture.orderId, capture.capturedOrder())
        clock.advance(Duration.ofMinutes(2))
        sender.send(capture.requestId) shouldBe RequestSendOutcome.Sent(capture.orderId)

        capture.captures().size shouldBe 0
        capture.request().remoteRef shouldBe capture.orderId
    }

    @Test
    fun `a read timeout followed by the order still authorized resends with the same key`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder(), delayMs = SLOW_MS)
        (sender.send(capture.requestId) is RequestSendOutcome.Retrying) shouldBe true

        FakePspTestServer.reset()
        support.stubOrder(
            capture.orderId,
            authorizedOrder(
                capture.reference,
                capture.orderId,
                amount = TOTAL,
                payment = authorizedPayment(capture.paymentId, amount = TOTAL),
            ),
        )
        capture.stubCapture(200, capture.capturedOrder())
        clock.advance(Duration.ofMinutes(2))
        sender.send(capture.requestId) shouldBe RequestSendOutcome.Sent(capture.orderId)

        capture.captures().map { it.getHeader("X-Idempotency-Key") } shouldBe listOf(capture.captureReference)
    }

    @Test
    fun `a read timeout followed by an order that is neither captured nor authorized stays ambiguous`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder(), delayMs = SLOW_MS)
        (sender.send(capture.requestId) is RequestSendOutcome.Retrying) shouldBe true

        FakePspTestServer.reset()
        support.stubOrder(capture.orderId, capture.capturedOrder(captured = "200.00"))
        clock.advance(Duration.ofMinutes(2))
        (sender.send(capture.requestId) is RequestSendOutcome.Retrying) shouldBe true

        capture.captures().size shouldBe 0
        capture.request().inFlight shouldBe true
        capture.request().remoteRef shouldBe null
    }

    @Test
    fun `a failed request retried after the intent expired never posts the capture`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder(), delayMs = SLOW_MS)
        (sender.send(capture.requestId) is RequestSendOutcome.Retrying) shouldBe true
        jdbc
            .sql("UPDATE payments.provider_request SET status = 'FAILED' WHERE id = :id")
            .param("id", capture.requestId)
            .update() shouldBe 1

        // O retry: de volta à fila, com a marca; a intenção venceu e a pré-autorização ficou segura.
        FakePspTestServer.reset()
        jdbc
            .sql("UPDATE payments.provider_request SET status = 'PENDING', attempts = 0 WHERE id = :id")
            .param("id", capture.requestId)
            .update() shouldBe 1
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET held_reason = 'UNKNOWN_STATE' WHERE authorization_id = :id",
            ).param("id", capture.authorization.value)
            .update() shouldBe 1
        support.stubOrder(
            capture.orderId,
            authorizedOrder(
                capture.reference,
                capture.orderId,
                amount = TOTAL,
                payment = authorizedPayment(capture.paymentId, amount = TOTAL),
            ),
        )
        capture.stubCapture(200, capture.capturedOrder())
        clock.advance(INTENT_VALIDITY.plusMinutes(5))
        capture.queue()

        val outcome = sender.send(capture.requestId)

        (outcome is RequestSendOutcome.Retrying) shouldBe true
        capture.captures().size shouldBe 0
        capture.request().inFlight shouldBe true
    }

    @Test
    fun `a request without the write mark is refused locally when the capture no longer fits`() {
        val expired = capture("300.00")
        expired.stubCapture(200, expired.capturedOrder())
        clock.advance(INTENT_VALIDITY.plusMinutes(1))
        expired.queue()
        sender.send(expired.requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        expired.captures().size shouldBe 0

        val held = capture("300.00")
        held.stubCapture(200, held.capturedOrder())
        jdbc
            .sql("UPDATE payments.terminal_authorization SET held_reason = 'MISMATCH' WHERE authorization_id = :id")
            .param("id", held.authorization.value)
            .update() shouldBe 1
        sender.send(held.requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        held.captures().size shouldBe 0

        val released = capture("300.00")
        released.stubCapture(200, released.capturedOrder())
        jdbc
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, card_authorization_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (gen_random_uuid(), 'CANCEL_TERMINAL_AUTHORIZATION', 'FAKE_PSP', :authorization, :reference,
                    'PENDING', 0, now(), false, now(), now(), 0)
                """.trimIndent(),
            ).param("authorization", released.authorization.value)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update() shouldBe 1
        sender.send(released.requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        released.captures().size shouldBe 0
    }

    @Test
    fun `the order query of the reconciliation never leaks the card data`() {
        val capture = capture("300.00")
        capture.stubCapture(200, capture.capturedOrder())
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${capture.orderId}")).willReturn(aResponse().withBody(capture.capturedOrder())),
        )

        sender.send(capture.requestId) shouldBe RequestSendOutcome.Sent(capture.orderId)

        support.rowsWithTestPan("payments.provider_request") shouldBe 0
        support.rowsWithTestPan("payments.card_authorization") shouldBe 0
    }

    private companion object {
        const val TOTAL = "500.00"
        const val SLOW_MS = 4_000
        val INTENT_VALIDITY: Duration = Duration.ofMinutes(10)
    }
}
