package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Os itens de `Riscos:` da E18 do M7 que a suíte ainda não atacava: o número de cartão da resposta (`first_digits`)
 * nunca chega a tabela nenhuma, na criação, na busca e na resposta que vira `UNKNOWN_OUTCOME`; o valor monetário (a
 * diferença de um centavo na order e no pagamento nunca confirma); e a corrida verificação x expiração da mesma
 * intenção (uma venda confirmada ou uma expiração com a venda tardia como divergência, nunca as duas nem erro).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalRiskAttacksTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = TerminalCheckTestSupport(payments, jdbc, clock)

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

    private fun assertNoPanAnywhere() {
        listOf(
            "payments.card_transaction",
            "payments.integration_call",
            "payments.provider_request",
            "payments.terminal_operation",
            "payments.payment_intent",
            "payments.confirmation_discrepancy",
            "audit.audit_entry",
            "shared.event_publication",
        ).forEach { withClue(it) { support.rowsWithTestPan(it) shouldBe 0 } }
    }

    private fun withPan(body: String): String =
        body.replace("\"transactions\"", "\"card\":{\"first_digits\":\"$TEST_PAN\"},\"transactions\"")

    @Test
    fun `the card digits reach no table through the creation, the search or an answer that becomes UNKNOWN_OUTCOME`() {
        // Criação: a resposta do POST traz o PAN em dois lugares.
        val started = support.started()
        val reference = support.reference(started.intentId)
        val orderId = TerminalCheckTestSupport.newOrderId()
        TerminalOperationTestSupport.stubCreate(
            reference,
            withPan(order(orderId, reference, "processed", payment())),
        )
        runCatching { payments.sendTerminalOperation(started.intentId) }
        FakePspServed.await("POST", ORDERS)

        // Resposta que não se entende (pagamento em processamento numa order aprovada) com o PAN.
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            withPan(order(sent.orderId, sent.reference, "processed", payment(), payment(status = "in_process"))),
        )
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.queries(sent.orderId) shouldBe 1

        // Busca: a order achada com o PAN.
        val found = support.started(expiresIn = Duration.ofMinutes(1))
        val foundRef = support.reference(found.intentId)
        val foundOrder = TerminalCheckTestSupport.newOrderId()
        TerminalOperationTestSupport.stubCreate(
            foundRef,
            TerminalOperationTestSupport.order(foundRef, id = foundOrder),
            delayMs = PAST_READ_TIMEOUT_DELAY_MS,
        )
        payments.sendTerminalOperation(found.intentId)
        FakePspServed.await("POST", ORDERS)
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(foundRef, withPan(order(foundOrder, foundRef, "processed", payment())))
        checks.check(found.intentId)
        (support.searches(foundRef) >= 1) shouldBe true

        assertNoPanAnywhere()
    }

    @Test
    fun `an order or payment amount one cent off or a total that is not the intent amount never confirms`() {
        val cases =
            mapOf(
                "order +1 centavo" to { s: TerminalCheckTestSupport.Sent ->
                    order(s.orderId, s.reference, "processed", payment(), amount = "50.01")
                },
                "order -1 centavo" to { s: TerminalCheckTestSupport.Sent ->
                    order(s.orderId, s.reference, "processed", payment(), amount = "49.99")
                },
                "pagamento +1 centavo" to { s: TerminalCheckTestSupport.Sent ->
                    order(s.orderId, s.reference, "processed", payment(amount = "50.01"))
                },
                "pagamento -1 centavo" to { s: TerminalCheckTestSupport.Sent ->
                    order(s.orderId, s.reference, "processed", payment(amount = "49.99"))
                },
            )
        cases.forEach { (name, body) ->
            withClue(name) {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                support.stubOrder(sent.orderId, body(sent))

                checks.check(sent.intentId) shouldBe
                    TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(sent.intentId).size shouldBe 0
                support.publications(sent.intentId) shouldBe 0
            }
        }
    }

    @Test
    fun `an amount without two decimals in the order or the payment is an unknown answer that never confirms`() {
        listOf("50", "50.0", "50.000", "5e1", "+50.00", " 50.00").forEach { text ->
            withClue(text) {
                val sent = support.sent()
                val body =
                    order(sent.orderId, sent.reference, "processed", payment())
                        .replace("\"total_amount\":\"50.00\"", "\"total_amount\":\"$text\"")
                support.stubOrder(sent.orderId, body)

                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(sent.intentId).size shouldBe 0
            }
            withClue("pagamento $text") {
                val sent = support.sent()
                val body =
                    order(sent.orderId, sent.reference, "processed", payment())
                        .replace("\"amount\":\"50.00\"", "\"amount\":\"$text\"")
                support.stubOrder(sent.orderId, body)

                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

                support.cardTransactions(sent.intentId).size shouldBe 0
            }
        }
    }

    @Test
    fun `a paid amount above the amount is ignored and the sale carries the intent amount`() {
        // Documentado (ARCHITECTURE 12.2, matriz da porta): vale o `amount`, nunca o `paid_amount`.
        val sent = support.sent()
        val body =
            order(sent.orderId, sent.reference, "processed", payment())
                .replace("\"paid_amount\":\"50.00\"", "\"paid_amount\":\"75.00\"")
        support.stubOrder(sent.orderId, body)

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed

        support.cardTransactions(sent.intentId).single().amount shouldBe support.intent(sent.intentId).amount
    }

    @Test
    fun `a verification racing the expiration of the same intent ends in one consistent state`() {
        repeat(ROUNDS) { round ->
            withClue("rodada $round") {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                clock.advance(Duration.ofMinutes(10))
                FakePspTestServer.server.stubFor(
                    get(urlEqualTo("$ORDERS/${sent.orderId}")).willReturn(
                        aResponse()
                            .withHeader("Content-Type", "application/json")
                            .withBody(order(sent.orderId, sent.reference, "processed", payment()))
                            .withFixedDelay(QUERY_DELAY_MS),
                    ),
                )
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                val verification: TerminalCheckOutcome
                val expired: Boolean
                try {
                    val a =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                checks.check(sent.intentId)
                            },
                        )
                    val b =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                expirations.expire(sent.intentId, ExpiryProof.NotPaid)
                            },
                        )
                    verification = a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    expired = b.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    pool.shutdownNow()
                }

                val status = support.intent(sent.intentId).status
                val sales = support.cardTransactions(sent.intentId)
                sales.size shouldBe 1
                when (status) {
                    PaymentIntentStatus.SUCCEEDED -> {
                        expired shouldBe false
                        verification shouldBe TerminalCheckOutcome.Confirmed
                        sales.single().outcome shouldBe CardReportOutcome.RECORDED
                        support.publications(sent.intentId) shouldBe 1
                        support.discrepancyKinds(sent.intentId) shouldBe emptyList()
                    }

                    PaymentIntentStatus.EXPIRED -> {
                        expired shouldBe true
                        verification shouldBe TerminalCheckOutcome.Discrepancy
                        sales.single().outcome shouldBe CardReportOutcome.DISCREPANCY
                        support.publications(sent.intentId) shouldBe 0
                        support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
                    }

                    else -> {
                        error("estado inesperado $status")
                    }
                }
            }
        }
    }

    private companion object {
        const val ROUNDS = 3
        const val TIMEOUT_SECONDS = 30L
        const val QUERY_DELAY_MS = 500
    }
}
