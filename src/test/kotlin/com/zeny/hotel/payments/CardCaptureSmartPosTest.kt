package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport.Companion.CAPTURED
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport.Companion.TOTAL
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalAuthorizationStore
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration

/**
 * A captura total ou parcial da pré-autorização Smart POS (D4, D5 e D8 da E26 do M7): o início cria a intenção de
 * captura ligada e o pedido `CAPTURE_TERMINAL_AUTHORIZATION`; o envio captura a order; a verificação por polling
 * confirma o capturado com um `PaymentSucceeded`, a transação `CAPTURE` do provedor e a sobra liberada, sempre com
 * `capturado + liberado = pré-autorizado`; as recusas do início, na ordem do contrato, não gravam nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList") // os beans da captura e do apoio
class CardCaptureSmartPosTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val terminals: TerminalAuthorizationStore,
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

    /** Captura [captured] de [total] e a confirma pelo polling; devolve a intenção de captura. */
    private fun capturedByPolling(
        authorized: CardCaptureSmartPosTestSupport.Authorized,
        captured: String,
        total: String = TOTAL,
    ): PaymentIntentId {
        val view = support.capture(authorized, captured)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized, captured, total = total))
        payments.sendCardCapture(view.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.authorizations.stubOrder(
            authorized.orderId,
            support.capturedOrder(authorized, captured, total = total),
        )
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        return view.intentId
    }

    @Test
    fun `a partial capture confirms the captured amount by polling and releases the rest`() {
        val authorized = support.authorized()
        val view = support.capture(authorized, "300.00")

        view.mode shouldBe CardMode.SMART_POS
        view.status shouldBe PaymentIntentStatus.PENDING
        view.amount shouldBe Money.of("300.00")
        val intent = payments.intent(view.intentId).shouldNotBeNull()
        intent.provider shouldBe FAKE_PSP
        view.expiresAt shouldBe intent.createdAt + properties.smartPos.intentValidity
        payments.cardAuthorization(authorized.id)?.captureIntentId shouldBe view.intentId
        val captureRequests = support.captureRequests(view.intentId)
        captureRequests shouldHaveSize 1
        captureRequests.single().first shouldBe "PENDING"
        captureRequests.single().second shouldBe intent.providerReference
        support.authorizations.row(authorized.id).nextCheckAt shouldBe intent.createdAt

        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId).intentId shouldBe view.intentId
        support.captures(authorized) shouldBe 1
        support.captureRequests(view.intentId).single().first shouldBe "SENT"
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed

        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        val events = support.succeededAmounts(view.intentId)
        events shouldHaveSize 1
        Money.of(checkNotNull(EVENT_AMOUNT.find(events.single())).groupValues[1]) shouldBe Money.of("300.00")
        val transaction = payments.cardTransactions(view.intentId).single()
        transaction.kind shouldBe CardTransactionKind.CAPTURE
        transaction.source shouldBe CardTransactionSource.PROVIDER
        transaction.mode shouldBe CardMode.SMART_POS
        transaction.amount shouldBe Money.of("300.00")
        transaction.brand.shouldNotBeNull()
        transaction.last4 shouldBe "4321"
        transaction.providerPaymentId shouldBe authorized.paymentId
        transaction.outcome shouldBe CardReportOutcome.RECORDED
        val captured = payments.cardAuthorization(authorized.id).shouldNotBeNull()
        captured.status shouldBe CardAuthorizationStatus.CAPTURED
        captured.capturedAmount shouldBe Money.of("300.00")
        captured.releasedAmount shouldBe Money.of("200.00")
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("300.00") to Money.of("200.00"))
        support.authorizations.rowsWithTestPan("payments.card_transaction") shouldBe 0

        // A verificação seguinte não acha mais nada a fazer: um só evento.
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.NotApplicable
        support.succeededAmounts(view.intentId) shouldHaveSize 1
    }

    @Test
    fun `the captured plus the released is always the pre authorized amount`() {
        listOf("499.99" to "0.01", "500.00" to "0.00", "0.01" to "499.99").forEach { (captured, released) ->
            val authorized = support.authorized()
            val intentId = capturedByPolling(authorized, captured)

            support.capturedAndReleased(authorized.id) shouldBe (Money.of(captured) to Money.of(released))
            payments.intent(intentId)?.amount shouldBe Money.of(captured)
            support.succeededAmounts(intentId) shouldHaveSize 1
        }
    }

    @Test
    fun `a capture above the pre authorized amount is refused and records nothing`() {
        val authorized = support.authorized()
        val before = support.rows()

        val error = shouldThrow<BusinessRuleException> { support.capture(authorized, "500.01") }

        error.code shouldBe PaymentsErrorCodes.CARD_CAPTURE_EXCEEDS_AUTHORIZED
        support.rows() shouldBe before
    }

    @Test
    fun `a non positive amount is refused as invalid`() {
        val authorized = support.authorized()
        val before = support.rows()

        shouldThrow<InvalidInputException> { support.capture(authorized, "0.00") }.code shouldBe
            PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        support.rows() shouldBe before
    }

    @Test
    fun `a second capture while the first is pending is 409 CARD_CAPTURE_IN_PROGRESS`() {
        val authorized = support.authorized()
        support.capture(authorized)
        val before = support.rows()

        shouldThrow<ConflictException> { support.capture(authorized, "100.00") }.code shouldBe
            PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS
        support.rows() shouldBe before
    }

    @Test
    fun `a captured authorization is no longer active`() {
        val authorized = support.authorized()
        capturedByPolling(authorized, CAPTURED)

        shouldThrow<ConflictException> { support.capture(authorized, "100.00") }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
    }

    @Test
    fun `an authorization past its validity is 422 CARD_AUTHORIZATION_EXPIRED`() {
        val authorized = support.authorized()
        val validUntil =
            support.authorizations
                .approval(authorized.id)
                .validUntil
                .shouldNotBeNull()
        val shift = Duration.between(clock.instant(), validUntil).plusMinutes(1)
        clock.advance(shift)
        try {
            val before = support.rows()

            shouldThrow<BusinessRuleException> { support.capture(authorized) }.code shouldBe
                PaymentsErrorCodes.CARD_AUTHORIZATION_EXPIRED
            support.rows() shouldBe before
        } finally {
            clock.advance(shift.negated())
        }
    }

    @Test
    fun `a held authorization is 409 CARD_AUTHORIZATION_NOT_ACTIVE`() {
        val authorized = support.authorized()
        terminals.hold(authorized.id, TerminalHoldReason.MISMATCH)
        val before = support.rows()

        shouldThrow<ConflictException> { support.capture(authorized) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
        support.rows() shouldBe before
    }

    @Test
    fun `the provider of the authorization without a connection is 422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`() {
        val authorized = support.authorized()
        jdbc.resetFakePspSettings()
        val before = support.rows()

        shouldThrow<BusinessRuleException> { support.capture(authorized) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
        support.rows() shouldBe before
    }

    @Test
    fun `the confirmed Smart POS capture intent is not refundable by the explicit branch`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        // A intenção de captura confirmada com um endToEndId: o ramo do Pix devolveria SUPPORTED (o FAKE_PSP devolve
        // Pix e tem conexão), então só o ramo explícito da captura Smart POS dá NOT_SUPPORTED aqui.
        jdbc
            .sql(
                "UPDATE payments.payment_intent SET status = 'SUCCEEDED', succeeded_at = created_at, " +
                    "end_to_end_id = :e2e WHERE id = :id AND status = 'PENDING'",
            ).param("e2e", "E12345678202612011000ABCDEFGHIJK")
            .param("id", view.intentId.value)
            .update() shouldBe 1

        payments.refundSupport(view.intentId) shouldBe RefundSupport.NOT_SUPPORTED
    }

    @Test
    fun `a capture days after the authorization keeps the short cadence until the order is captured`() {
        val authorized = support.authorized()
        val shift = Duration.ofDays(2)
        clock.advance(shift)
        try {
            val view = support.capture(authorized)
            support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))

            // A verificação devida agora roda antes de a captura sair: a próxima fica na cadência curta, não em 30 min.
            checks.check(authorized.id) shouldBe TerminalCheckOutcome.StillPending

            val next = support.authorizations.row(authorized.id).nextCheckAt
            (Duration.between(clock.instant(), next) <= Duration.ofSeconds(SHORT_CADENCE_SECONDS)) shouldBe true
            payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.PENDING
        } finally {
            clock.advance(shift.negated())
        }
    }

    @Test
    fun `a release days after the authorization keeps the short cadence until the order is canceled`() {
        val authorized = support.authorized()
        val shift = Duration.ofDays(2)
        clock.advance(shift)
        try {
            payments.releaseCardAuthorization(authorized.id)
            support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))

            checks.check(authorized.id)

            val next = support.authorizations.row(authorized.id).nextCheckAt
            (Duration.between(clock.instant(), next) <= Duration.ofSeconds(SHORT_CADENCE_SECONDS)) shouldBe true
            support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
        } finally {
            clock.advance(shift.negated())
        }
    }

    private companion object {
        val EVENT_AMOUNT = Regex("\"amount\"\\s*:\\s*\"?([0-9.]+)\"?")
        const val SHORT_CADENCE_SECONDS = 30L
    }
}
