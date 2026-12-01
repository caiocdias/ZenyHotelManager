package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport.Companion.TOTAL
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor

/**
 * A liberação sem captura da pré-autorização Smart POS (D6 da E26 do M7): o pedido `CANCEL_TERMINAL_AUTHORIZATION` é
 * gravado e enviado, e só a consulta com a order `canceled` passa a pré-autorização a `RELEASED`, com tudo liberado e
 * sem `PaymentSucceeded`; as recusas na ordem do contrato não gravam nada; a incerteza do cancelamento nunca reenvia
 * às cegas nem libera sem prova.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans da liberação e do apoio; um teste por contrato
class CardAuthorizationSmartPosReleaseTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val mockMvc: MockMvc,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun canceledOrder(authorized: CardCaptureSmartPosTestSupport.Authorized) =
        order(authorized.reference, "canceled", authorized.orderId, amount = TOTAL)

    private fun stubCancelSlow(orderId: String) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("$ORDERS/$orderId/cancel")).willReturn(
                aResponse().withStatus(200).withFixedDelay(SLOW_MS).withBody("{}"),
            ),
        )
    }

    /** A liberação pedida e enviada (o cancelamento aceito), a order ainda no que [stubbed] diz. */
    private fun releasedAndSent(authorized: CardCaptureSmartPosTestSupport.Authorized) {
        val requested = payments.releaseCardAuthorization(authorized.id)
        requested.releaseStatus shouldBe TerminalOperationRequestStatus.PENDING
        support.authorizations.stubCancel(authorized.orderId, 200, canceledOrder(authorized))
        payments.sendCardAuthorizationRelease(authorized.id).releaseStatus shouldBe TerminalOperationRequestStatus.SENT
    }

    @Test
    fun `a release is sent and confirmed by polling as RELEASED with everything released and no payment`() {
        val authorized = support.authorized()
        val before = support.rows()

        val requested = payments.releaseCardAuthorization(authorized.id)

        requested.releaseStatus shouldBe TerminalOperationRequestStatus.PENDING
        val cancel = support.authorizations.cancelRows(authorized.id).single()
        cancel.status shouldBe "PENDING"
        support.authorizations.approval(authorized.id).status shouldBe "AUTHORIZED"
        (support.authorizations.row(authorized.id).nextCheckAt <= clock.instant()) shouldBe true

        support.authorizations.stubCancel(authorized.orderId, 200, canceledOrder(authorized))
        payments.sendCardAuthorizationRelease(authorized.id).releaseStatus shouldBe TerminalOperationRequestStatus.SENT
        support.authorizations.cancels(authorized.orderId) shouldBe 1
        support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed

        support.authorizations.approval(authorized.id).status shouldBe "RELEASED"
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("0.00") to Money.of(TOTAL))
        val view = payments.cardAuthorization(authorized.id).shouldNotBeNull()
        view.status shouldBe CardAuthorizationStatus.RELEASED
        view.releasedAmount shouldBe Money.of(TOTAL)
        view.capturedAmount shouldBe Money.of("0.00")
        payments.cardAuthorizationTerminal(authorized.id)?.releaseStatus shouldBe TerminalOperationRequestStatus.SENT
        support.rows().second shouldBe before.second
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.NotApplicable
    }

    @Test
    fun `the webhook notice confirms the release by the query`() {
        val authorized = support.authorized()
        releasedAndSent(authorized)
        support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(authorized.orderId)).status shouldBe NO_CONTENT

        support.authorizations.approval(authorized.id).status shouldBe "RELEASED"
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("0.00") to Money.of(TOTAL))
    }

    @Test
    fun `repeating the release writes no second request and reads the same state`() {
        val authorized = support.authorized()
        payments.releaseCardAuthorization(authorized.id)
        val before = support.rows()

        val again = payments.releaseCardAuthorization(authorized.id)

        again.releaseStatus shouldBe TerminalOperationRequestStatus.PENDING
        support.authorizations.cancelRows(authorized.id).size shouldBe 1
        support.rows() shouldBe before

        support.authorizations.stubCancel(authorized.orderId, 200, canceledOrder(authorized))
        payments.sendCardAuthorizationRelease(authorized.id)
        support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        payments.releaseCardAuthorization(authorized.id).releaseStatus shouldBe TerminalOperationRequestStatus.SENT
        support.authorizations.cancelRows(authorized.id).size shouldBe 1
    }

    @Test
    fun `a TEF authorization is 422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED and nothing is written`() {
        val id = UUID.randomUUID()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 100.00, 'TEF', 'PENDING',
                    now() + interval '1 day', now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .update()
        val before = support.rows()

        shouldThrow<BusinessRuleException> { payments.releaseCardAuthorization(CardAuthorizationId(id)) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED
        support.rows() shouldBe before
    }

    @Test
    fun `an authorization still pending is 409 CARD_AUTHORIZATION_NOT_ACTIVE`() {
        val sent = support.authorizations.sent()
        val before = support.rows()

        shouldThrow<ConflictException> { payments.releaseCardAuthorization(sent.id) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
        support.rows() shouldBe before
    }

    @Test
    fun `the provider of the authorization without a connection is 422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`() {
        val authorized = support.authorized()
        jdbc.resetFakePspSettings()
        val before = support.rows()

        shouldThrow<BusinessRuleException> { payments.releaseCardAuthorization(authorized.id) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
        support.rows() shouldBe before
    }

    @Test
    fun `an authorization past its validity is still released`() {
        val authorized = support.authorized()
        val validUntil =
            support.authorizations
                .approval(authorized.id)
                .validUntil
                .shouldNotBeNull()
        val shift = Duration.between(clock.instant(), validUntil).plusMinutes(1)
        clock.advance(shift)
        try {
            payments.cardAuthorization(authorized.id)?.status shouldBe CardAuthorizationStatus.EXPIRED

            releasedAndSent(authorized)
            support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))
            checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed

            support.authorizations.approval(authorized.id).status shouldBe "RELEASED"
            support.capturedAndReleased(authorized.id) shouldBe (Money.of("0.00") to Money.of(TOTAL))
        } finally {
            clock.advance(shift.negated())
        }
    }

    @Test
    fun `a pending capture is 409 CARD_CAPTURE_IN_PROGRESS for the release and nothing is written`() {
        val authorized = support.authorized()
        support.capture(authorized)
        val before = support.rows()

        shouldThrow<ConflictException> { payments.releaseCardAuthorization(authorized.id) }.code shouldBe
            PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS
        support.rows() shouldBe before
        support.authorizations.cancelRows(authorized.id) shouldBe emptyList()
    }

    @Test
    fun `a capture after the release was requested is 409 CARD_RELEASE_IN_PROGRESS, even with the request dismissed`() {
        val authorized = support.authorized()
        payments.releaseCardAuthorization(authorized.id)
        val before = support.rows()

        shouldThrow<ConflictException> { support.capture(authorized) }.code shouldBe
            PaymentsErrorCodes.CARD_RELEASE_IN_PROGRESS
        support.rows() shouldBe before

        listOf(
            "SET status = 'FAILED', attempts = 1, last_failure = 'VALIDATION'",
            "SET status = 'DISMISSED'",
        ).forEach { change ->
            jdbc
                .sql(
                    "UPDATE payments.provider_request $change " +
                        "WHERE card_authorization_id = :id AND operation = 'CANCEL_TERMINAL_AUTHORIZATION'",
                ).param("id", authorized.id.value)
                .update() shouldBe 1
        }
        shouldThrow<ConflictException> { support.capture(authorized) }.code shouldBe
            PaymentsErrorCodes.CARD_RELEASE_IN_PROGRESS
        support.rows() shouldBe before
    }

    @Test
    fun `a cancel that timed out and a canceled order sends no second cancel and releases`() {
        val authorized = support.authorized()
        payments.releaseCardAuthorization(authorized.id)
        stubCancelSlow(authorized.orderId)
        payments.sendCardAuthorizationRelease(authorized.id).releaseStatus shouldBe
            TerminalOperationRequestStatus.PENDING
        val pending = support.authorizations.cancelRows(authorized.id).single()
        requestStore.find(pending.id)?.inFlight shouldBe true

        support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        support.authorizations.approval(authorized.id).status shouldBe "RELEASED"

        support.authorizations.stubCancel(authorized.orderId, 200, canceledOrder(authorized))
        FakePspServed.clear()
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(authorized.orderId)
        FakePspServed.count("POST", "$ORDERS/${authorized.orderId}/cancel") shouldBe 0
        support.authorizations
            .cancelRows(authorized.id)
            .single()
            .status shouldBe "SENT"
    }

    @Test
    fun `a cancel that timed out with the order still authorized is resent with the same key`() {
        val authorized = support.authorized()
        payments.releaseCardAuthorization(authorized.id)
        stubCancelSlow(authorized.orderId)
        payments.sendCardAuthorizationRelease(authorized.id)
        val pending = support.authorizations.cancelRows(authorized.id).single()

        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.StillPending
        support.authorizations.approval(authorized.id).status shouldBe "AUTHORIZED"

        support.authorizations.stubCancel(authorized.orderId, 200, canceledOrder(authorized))
        FakePspServed.clear()
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(authorized.orderId)

        FakePspTestServer.server
            .findAll(postRequestedFor(urlEqualTo("$ORDERS/${authorized.orderId}/cancel")))
            .map { it.getHeader("X-Idempotency-Key") } shouldBe listOf(pending.reference, pending.reference)
        support.authorizations.stubOrder(authorized.orderId, canceledOrder(authorized))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        support.authorizations.approval(authorized.id).status shouldBe "RELEASED"
    }

    @Test
    fun `a sent cancel with the order still authorized past the margin holds the authorization as unknown`() {
        val authorized = support.authorized()
        releasedAndSent(authorized)
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.StillPending
        support.authorizations.row(authorized.id).heldReason shouldBe null

        clock.advance(properties.smartPos.intentValidity + properties.smartPos.expiryGrace + Duration.ofMinutes(1))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        support.authorizations.row(authorized.id).heldReason shouldBe "UNKNOWN_STATE"
        support.authorizations.approval(authorized.id).status shouldBe "AUTHORIZED"
        shouldThrow<ConflictException> { support.capture(authorized) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
        payments.cardAuthorizationTerminal(authorized.id)?.held shouldBe true
    }

    @Test
    fun `an authorization captured outside is held as a mismatch by the release`() {
        val authorized = support.authorized()
        releasedAndSent(authorized)
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

        support.authorizations.approval(authorized.id).status shouldBe "AUTHORIZED"
    }

    @Test
    fun `an expired authorization with the expiry cancel of E23 is 409 CARD_AUTHORIZATION_NOT_ACTIVE`() {
        val sent = support.authorizations.sent(expiresIn = Duration.ofMinutes(1))
        support.authorizations.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        support.authorizations.stubCancel(sent.orderId, 409)
        clock.advance(Duration.ofMinutes(4))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.authorizations.cancelRows(sent.id).size shouldBe 1
        val before = support.rows()

        shouldThrow<ConflictException> { payments.releaseCardAuthorization(sent.id) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
        support.rows() shouldBe before
    }

    private companion object {
        const val SLOW_MS = 4_000
        const val NO_CONTENT = 204
    }
}
