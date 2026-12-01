package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport.Companion.TOTAL
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O que a verificação faz com a captura Smart POS que não se confirma (D5 da E26 do M7): a order capturada com outro
 * valor ou outro pagamento segura a pré-autorização sem evento; a order cancelada com a captura pendente falha a
 * intenção e segura a pré-autorização; o pedido que nunca saiu vence a intenção depois da validade mais a margem e a
 * pré-autorização aceita nova captura; a captura achada com a intenção já final é a divergência, sem evento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class CardCaptureSmartPosMismatchTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val expirations: PaymentIntentService,
) : FakePspIntegrationTest() {
    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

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

    /** A captura de 300,00 enviada, com a order capturada que o provedor devolveu ao envio. */
    private fun sentCapture(authorized: CardCaptureSmartPosTestSupport.Authorized): PaymentIntentId {
        val view = support.capture(authorized)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        return view.intentId
    }

    private fun assertHeldWithoutPayment(
        authorized: CardCaptureSmartPosTestSupport.Authorized,
        intentId: PaymentIntentId,
        reason: TerminalHoldReason,
        intentStatus: PaymentIntentStatus,
    ) {
        support.authorizations.row(authorized.id).heldReason shouldBe reason.name
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
        payments.intent(intentId)?.status shouldBe intentStatus
        support.succeededAmounts(intentId).shouldBeEmpty()
    }

    @Test
    fun `an order captured with another amount holds the authorization and leaves the intent pending`() {
        val authorized = support.authorized()
        val intentId = sentCapture(authorized)
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized, captured = "200.00"))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

        assertHeldWithoutPayment(authorized, intentId, TerminalHoldReason.MISMATCH, PaymentIntentStatus.PENDING)
        payments.cardTransactions(intentId).shouldBeEmpty()
    }

    @Test
    fun `an order captured with another payment holds the authorization and leaves the intent pending`() {
        val authorized = support.authorized()
        val intentId = sentCapture(authorized)
        support.authorizations.stubOrder(
            authorized.orderId,
            support.capturedOrder(authorized, paymentId = newPaymentId()),
        )

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

        assertHeldWithoutPayment(authorized, intentId, TerminalHoldReason.MISMATCH, PaymentIntentStatus.PENDING)
        payments.cardTransactions(intentId).shouldBeEmpty()
    }

    @Test
    fun `a canceled order with the capture pending fails the intent and holds the authorization`() {
        val authorized = support.authorized()
        val intentId = sentCapture(authorized)
        support.authorizations.stubOrder(
            authorized.orderId,
            order(authorized.reference, "canceled", authorized.orderId, amount = TOTAL),
        )

        checks.check(authorized.id)

        assertHeldWithoutPayment(authorized, intentId, TerminalHoldReason.UNKNOWN_STATE, PaymentIntentStatus.FAILED)
    }

    @Test
    fun `a capture never sent expires after the validity and the grace and a new capture is accepted`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        val shift = properties.smartPos.intentValidity + properties.smartPos.expiryGrace

        clock.advance(properties.smartPos.intentValidity)
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.StillPending
        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.PENDING

        clock.advance(properties.smartPos.expiryGrace)
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Expired

        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.EXPIRED
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
        support.authorizations.row(authorized.id).heldReason shouldBe null
        support.captures(authorized) shouldBe 0
        support.capture(authorized, "100.00").status shouldBe PaymentIntentStatus.PENDING
        clock.advance(shift.negated())
    }

    @Test
    fun `a sent capture with the order still authorized after the validity and the grace holds the authorization`() {
        val authorized = support.authorized()
        val intentId = sentCapture(authorized)
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        val shift = properties.smartPos.intentValidity + properties.smartPos.expiryGrace

        clock.advance(shift)
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        assertHeldWithoutPayment(authorized, intentId, TerminalHoldReason.UNKNOWN_STATE, PaymentIntentStatus.PENDING)
        clock.advance(shift.negated())
    }

    @Test
    fun `a capture found with the intent already final is a discrepancy without PaymentSucceeded`() {
        val authorized = support.authorized()
        val intentId = sentCapture(authorized)
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${authorized.orderId}")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(support.capturedOrder(authorized))
                    .withFixedDelay(QUERY_DELAY_MS),
            ),
        )
        val shift = properties.smartPos.intentValidity
        clock.advance(shift)
        val pool = Executors.newSingleThreadExecutor()
        val outcome =
            try {
                val check = pool.submit(Callable { checks.check(authorized.id) })
                // A verificação já leu a intenção pendente e espera a consulta: a intenção vence no meio.
                Thread.sleep(EXPIRE_AFTER_MS)
                expirations.expire(intentId, ExpiryProof.NotPaid) shouldBe true
                check.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }

        outcome shouldBe TerminalCheckOutcome.Discrepancy
        assertHeldWithoutPayment(authorized, intentId, TerminalHoldReason.UNKNOWN_STATE, PaymentIntentStatus.EXPIRED)
        val transaction = payments.cardTransactions(intentId).single()
        transaction.kind shouldBe CardTransactionKind.CAPTURE
        transaction.outcome shouldBe CardReportOutcome.DISCREPANCY
        support.discrepancyKinds(intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
        support.capturedAndReleased(authorized.id).first.isPositive() shouldBe false
        clock.advance(shift.negated())
    }

    private companion object {
        const val QUERY_DELAY_MS = 1_500
        const val EXPIRE_AFTER_MS = 500L
        const val TIMEOUT_SECONDS = 20L
    }
}
