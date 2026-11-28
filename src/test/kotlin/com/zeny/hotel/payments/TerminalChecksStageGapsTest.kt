package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.TerminalCheckOutcome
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
 * Lacunas do testador na verificação da operação de terminal (E18 do M7, Task 3): a busca por referência da
 * verificação (não a do envio) que acha duas orders ou uma que não casa fica pendente, sem vencer e sem `POST`; a marca
 * de outro ambiente não busca e não vence; duas verificações concorrentes da mesma order aprovada gravam uma venda e
 * um evento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalChecksStageGapsTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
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

    /** Criação com a resposta além do prazo de leitura: o pedido fica marcado, sem `SENT`. */
    private fun markedWithoutSent(): TerminalCheckTestSupport.Sent {
        val started = support.started(expiresIn = Duration.ofMinutes(1))
        val reference = support.reference(started.intentId)
        val orderId = TerminalCheckTestSupport.newOrderId()
        TerminalOperationTestSupport.stubCreate(
            reference,
            TerminalOperationTestSupport.order(reference, id = orderId),
            delayMs = PAST_READ_TIMEOUT_DELAY_MS,
        )
        payments.sendTerminalOperation(started.intentId).requestStatus shouldBe TerminalOperationRequestStatus.PENDING
        FakePspServed.await("POST", ORDERS)
        return TerminalCheckTestSupport.Sent(started.intentId, reference, orderId)
    }

    @Test
    fun `a verification search with two orders or one that does not match stays pending and posts nothing`() {
        val mismatches =
            listOf(
                "two orders" to { s: TerminalCheckTestSupport.Sent ->
                    listOf(
                        order(s.orderId, s.reference, "processed", payment()),
                        order(TerminalCheckTestSupport.newOrderId(), s.reference, "processed", payment()),
                    )
                },
                "another amount" to { s: TerminalCheckTestSupport.Sent ->
                    listOf(order(s.orderId, s.reference, "processed", payment(amount = "51.00"), amount = "51.00"))
                },
                "another terminal" to { s: TerminalCheckTestSupport.Sent ->
                    listOf(order(s.orderId, s.reference, "processed", payment(), terminal = "OTHER_TERMINAL"))
                },
            )
        mismatches.forEach { (name, orders) ->
            withClue(name) {
                val marked = markedWithoutSent()
                clock.advance(Duration.ofMinutes(4))
                TerminalOperationTestSupport.stubSearch(marked.reference, *orders(marked).toTypedArray())

                checks.check(marked.intentId) shouldBe TerminalCheckOutcome.StillPending

                support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(marked.intentId).size shouldBe 0
                support.publications(marked.intentId) shouldBe 0
                support.creations(marked.reference) shouldBe 1
                FakePspTestServer.server.verify(
                    1,
                    postRequestedFor(urlEqualTo(ORDERS)).withRequestBody(
                        containing(marked.reference),
                    ),
                )
            }
        }
    }

    @Test
    fun `a mark from another environment neither searches nor expires the intent`() {
        val marked = markedWithoutSent()
        jdbc
            .sql(
                "UPDATE payments.provider_request SET claimed_environment = 'PRODUCTION' WHERE payment_intent_id = :id",
            ).param("id", marked.intentId.value)
            .update() shouldBe 1
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(marked.reference)

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.NotApplicable

        support.searches(marked.reference) shouldBe 0
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `two concurrent verifications of the same approved order record one sale and one event`() {
        val sent = support.sent()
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
        val outcomes =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            checks.check(sent.intentId)
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        outcomes.count { it == TerminalCheckOutcome.Confirmed } shouldBe 1
        outcomes
            .filter { it != TerminalCheckOutcome.Confirmed }
            .forEach { (it == TerminalCheckOutcome.AlreadyConfirmed) shouldBe true }
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.cardTransactions(sent.intentId).size shouldBe 1
        support.publications(sent.intentId) shouldBe 1
        support.discrepancyKinds(sent.intentId) shouldBe emptyList()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val QUERY_DELAY_MS = 500
    }
}
