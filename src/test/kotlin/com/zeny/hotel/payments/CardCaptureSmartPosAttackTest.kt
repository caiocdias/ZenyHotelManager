package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.sql.Timestamp
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador à captura Smart POS (E26 do M7): o `PaymentSucceeded` leva exatamente o capturado nas bordas
 * (0,01, o total, 1.000.000,00); o `retry` manual de uma captura `FAILED` no meio do vencimento `NotPaid` nunca
 * captura no adquirente; a captura achada com a intenção já final, com a corrida sincronizada pelo diário do
 * WireMock (sem depender do relógio de parede); a order aprovada com captura automática não confirma; os endpoints
 * novos sem token são `401`; o pedido da captura (dono intenção) não aparece nos endpoints novos.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
@Suppress("LongParameterList") // os beans da verificação, dos pedidos e do apoio
class CardCaptureSmartPosAttackTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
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

    private fun capturedByPolling(
        authorized: CardCaptureSmartPosTestSupport.Authorized,
        captured: String,
        total: String,
    ): PaymentIntentId {
        val view = support.capture(authorized, captured)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized, captured, total = total))
        payments.sendCardCapture(view.intentId)
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized, captured, total = total))
        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        return view.intentId
    }

    /** O valor de cada `PaymentSucceeded` da intenção [id], lido do evento serializado. */
    private fun succeededValues(id: PaymentIntentId): List<Money> =
        support.succeededAmounts(id).map { event ->
            val match = checkNotNull(AMOUNT.find(event)) { "sem amount no evento: $event" }
            Money.of(match.groupValues[1])
        }

    private fun captureRequestId(intentId: PaymentIntentId): UUID =
        jdbc
            .sql(
                "SELECT id FROM payments.provider_request " +
                    "WHERE payment_intent_id = :id AND operation = 'CAPTURE_TERMINAL_AUTHORIZATION'",
            ).param("id", intentId.value)
            .query(UUID::class.java)
            .single()

    private fun orderQueries(orderId: String): Int =
        FakePspTestServer.server.findAll(getRequestedFor(urlEqualTo("$ORDERS/$orderId"))).size

    /** Espera (com prazo) o servidor receber a consulta número [count] da order: a verificação está na consulta. */
    private fun awaitOrderQuery(
        orderId: String,
        count: Int,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS)
        while (orderQueries(orderId) < count) {
            check(System.nanoTime() < deadline) { "a consulta da order não chegou ao servidor" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun stubSlowOrder(
        orderId: String,
        body: String,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/$orderId")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .withFixedDelay(SLOW_QUERY_MS),
            ),
        )
    }

    @Test
    fun `the PaymentSucceeded carries exactly the captured amount at the borders, never the pre authorized`() {
        listOf(
            Triple("0.01", "500.00", "499.99"),
            Triple("500.00", "500.00", "0.00"),
            Triple("999999.99", "1000000.00", "0.01"),
            Triple("1000000.00", "1000000.00", "0.00"),
        ).forEach { (captured, total, released) ->
            withClue("$captured de $total") {
                val authorized = support.authorized(total)
                val intentId = capturedByPolling(authorized, captured, total)

                succeededValues(intentId) shouldBe listOf(Money.of(captured))
                support.capturedAndReleased(authorized.id) shouldBe (Money.of(captured) to Money.of(released))
                val view = payments.cardAuthorization(authorized.id)!!
                view.capturedAmount + view.releasedAmount shouldBe Money.of(total)
                payments.cardTransactions(intentId).single().amount shouldBe Money.of(captured)
            }
        }
    }

    @Test
    fun `a manual retry of a failed capture during the NotPaid expiry check never posts a second capture`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        // A captura sai e a resposta não chega: o pedido guarda a marca de escrita; as tentativas se esgotam (FAILED).
        stubSlowCapture(authorized, CAPTURE_TIMEOUT_MS)
        payments.sendCardCapture(view.intentId)
        val requestId = captureRequestId(view.intentId)
        requestStore.find(requestId)!!.inFlight shouldBe true
        exhaust(requestId)
        support.captures(authorized) shouldBe 1
        val shift = properties.smartPos.intentValidity + properties.smartPos.expiryGrace
        clock.advance(shift)
        stubSlowOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        val queriesBefore = orderQueries(authorized.orderId)
        val pool = Executors.newSingleThreadExecutor()
        val outcome =
            try {
                val check = pool.submit(Callable { checks.check(authorized.id) })
                // A verificação consulta a order (ainda AUTHORIZED): o operador reenfileira o FAILED e o job envia.
                awaitOrderQuery(authorized.orderId, queriesBefore + 1)
                retryByApi(requestId)
                queue(requestId)
                runCatching { sender.send(requestId) }
                check.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
                clock.advance(shift.negated())
            }

        withClue("capturas no adquirente") { support.captures(authorized) shouldBe 1 }
        outcome shouldNotBe TerminalCheckOutcome.Confirmed
        payments.intent(view.intentId)?.status shouldNotBe PaymentIntentStatus.SUCCEEDED
        support.succeededAmounts(view.intentId).shouldBeEmpty()
        payments.cardTransactions(view.intentId).shouldBeEmpty()
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
        support.capturedAndReleased(authorized.id).first.isPositive() shouldBe false
    }

    private fun stubSlowCapture(
        authorized: CardCaptureSmartPosTestSupport.Authorized,
        delayMs: Int,
    ) {
        FakePspTestServer.server.stubFor(
            com.github.tomakehurst.wiremock.client.WireMock
                .post(urlEqualTo("$ORDERS/${authorized.orderId}/capture"))
                .willReturn(
                    aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody(support.capturedOrder(authorized))
                        .withFixedDelay(delayMs),
                ),
        )
    }

    /** As tentativas do pedido [id] esgotadas: `FAILED`, com a marca de escrita preservada. */
    private fun exhaust(id: UUID) {
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', attempts = 5, " +
                    "last_failure = 'VALIDATION', claim_token = NULL WHERE id = :id",
            ).param("id", id)
            .update() shouldBe 1
    }

    private fun queue(id: UUID) {
        jdbc
            .sql("UPDATE payments.provider_request SET next_attempt_at = :now WHERE id = :id")
            .param("now", Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)))
            .param("id", id)
            .update()
    }

    /** O `retry` manual pela API dos pedidos com dono intenção, como o operador. */
    private fun retryByApi(id: UUID) {
        with(iam) {
            val manager =
                createUserWith(
                    TestGrant(
                        PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                        PermissionScope.ALL,
                    ),
                ).id.value
            call(HttpMethod.POST, "$OLD_PATH/$id/retry", asUser(manager)).ok()
        }
    }

    @Test
    fun `a retry of a failed capture after the expiry is refused locally and never reaches the acquirer`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.stubCapture(authorized, 409, "{}")
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        val requestId = captureRequestId(view.intentId)
        val shift = properties.smartPos.intentValidity + properties.smartPos.expiryGrace
        clock.advance(shift)
        try {
            checks.check(authorized.id) shouldBe TerminalCheckOutcome.Expired
            payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.EXPIRED

            retryByApi(requestId)
            queue(requestId)
            sender.send(requestId)
        } finally {
            clock.advance(shift.negated())
        }

        support.captures(authorized) shouldBe 1
        requestStore.find(requestId)!!.status shouldBe ProviderRequestStatus.FAILED
        requestStore.find(requestId)!!.inFlight shouldBe false
        support.succeededAmounts(view.intentId).shouldBeEmpty()
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
    }

    @Test
    fun `a capture found with the intent already final is a discrepancy, synchronized on the query`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        val intentId = view.intentId
        stubSlowOrder(authorized.orderId, support.capturedOrder(authorized))
        val shift = properties.smartPos.intentValidity
        clock.advance(shift)
        val queriesBefore = orderQueries(authorized.orderId)
        val pool = Executors.newSingleThreadExecutor()
        val outcome =
            try {
                val check = pool.submit(Callable { checks.check(authorized.id) })
                awaitOrderQuery(authorized.orderId, queriesBefore + 1)
                expirations.expire(intentId, ExpiryProof.NotPaid) shouldBe true
                check.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
                clock.advance(shift.negated())
            }

        outcome shouldBe TerminalCheckOutcome.Discrepancy
        support.authorizations.row(authorized.id).heldReason shouldBe TerminalHoldReason.UNKNOWN_STATE.name
        payments.intent(intentId)?.status shouldBe PaymentIntentStatus.EXPIRED
        support.succeededAmounts(intentId).shouldBeEmpty()
        payments.cardTransactions(intentId).single().outcome shouldBe CardReportOutcome.DISCREPANCY
        support.discrepancyKinds(intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
        support.capturedAndReleased(authorized.id).first.isPositive() shouldBe false
    }

    @Test
    fun `an approved order with automatic capture never confirms the manual capture`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        val automatic = support.capturedOrder(authorized).replace("\"manual\"", "\"automatic\"")
        support.stubCapture(authorized, 200, automatic)
        payments.sendCardCapture(view.intentId)
        support.captureRequests(view.intentId).single().first shouldNotBe "SENT"
        support.authorizations.stubOrder(authorized.orderId, automatic)

        checks.check(authorized.id) shouldNotBe TerminalCheckOutcome.Confirmed

        payments.intent(view.intentId)?.status shouldNotBe PaymentIntentStatus.SUCCEEDED
        support.succeededAmounts(view.intentId).shouldBeEmpty()
        payments.cardTransactions(view.intentId).shouldBeEmpty()
        support.authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
    }

    @Test
    fun `the new endpoints without a token are 401 and the capture request owned by an intent is 404 there`() {
        val authorized = support.authorized()
        val view = support.capture(authorized)
        support.stubCapture(authorized, 409, "{}")
        support.authorizations.stubOrder(authorized.orderId, support.stillAuthorizedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        val captureRequest = captureRequestId(view.intentId)
        val anonymous = RequestPostProcessor { it }

        with(iam) {
            call(HttpMethod.GET, PATH, anonymous).status shouldBe UNAUTHORIZED
            listOf("retry", "dismiss").forEach { action ->
                withClue(action) {
                    call(HttpMethod.POST, "$PATH/$captureRequest/$action", anonymous).status shouldBe UNAUTHORIZED
                }
            }
            requestStore.find(captureRequest)!!.status shouldBe ProviderRequestStatus.FAILED

            val manager =
                createUserWith(
                    TestGrant(
                        PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                        PermissionScope.ALL,
                    ),
                ).id.value
            listOf("retry", "dismiss").forEach { action ->
                withClue(action) {
                    call(HttpMethod.POST, "$PATH/$captureRequest/$action", asUser(manager))
                        .problem(NOT_FOUND, "PAYMENT_REQUEST_NOT_FOUND")
                }
            }
            requestStore.find(captureRequest)!!.status shouldBe ProviderRequestStatus.FAILED
            val listed = call(HttpMethod.GET, "$PATH?limit=200", asUser(manager)).ok().toString()
            listed shouldNotContain captureRequest.toString()
            listed shouldNotContain authorized.orderId
            listed shouldNotContain authorized.reference
            support.captureRequests(view.intentId) shouldHaveSize 1
        }
    }

    private companion object {
        val AMOUNT = Regex("\"amount\"\\s*:\\s*\"?([0-9.]+)\"?")
        const val PATH = "/api/v1/card-authorization-provider-requests"
        const val SLOW_QUERY_MS = 1_500
        const val CAPTURE_TIMEOUT_MS = 2_500
        const val OLD_PATH = "/api/v1/payment-provider-requests"
        const val AWAIT_SECONDS = 10L
        const val POLL_MS = 10L
        const val TIMEOUT_SECONDS = 20L
        const val UNAUTHORIZED = 401
        const val NOT_FOUND = 404
    }
}
