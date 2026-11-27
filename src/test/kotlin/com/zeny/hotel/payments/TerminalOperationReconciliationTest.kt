package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDER_ID
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalOperationRequestHandler
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Um pedido por intenção e a conciliação da operação de terminal (D4 e Review Focus 4 da E18 do M7), contra o
 * `FAKE_PSP` no WireMock: o enfileiramento repetido devolve o mesmo pedido; o envio direto e o job soltos juntos fazem
 * uma única criação; depois de uma resposta incerta (timeout de leitura) a busca pela referência decide: uma order que
 * casa grava `SENT` sem segunda criação, nenhuma reenvia com a mesma referência (só com a intenção ainda `PENDING` e
 * não vencida), e duas, uma que não casa ou a intenção que já não pode receber a order não reenviam nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do envio e do apoio
class TerminalOperationReconciliationTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val handler: TerminalOperationRequestHandler,
) : FakePspIntegrationTest() {
    private val support = TerminalOperationTestSupport(payments, jdbc)
    private val pool: ExecutorService = Executors.newFixedThreadPool(2)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        pool.shutdownNow()
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `enqueueing the same intent again returns the same request`() {
        val started = support.start()

        val first = requests.enqueueTerminalOperation(started.intentId)
        val second = requests.enqueueTerminalOperation(started.intentId)

        first.id shouldBe support.requestId(started.intentId)
        second.id shouldBe first.id
        jdbc
            .sql("SELECT count(*) FROM payments.provider_request WHERE payment_intent_id = :id")
            .param("id", started.intentId.value)
            .query(Long::class.java)
            .single() shouldBe 1L
    }

    @Test
    fun `a direct send and the job released together create the order exactly once`() {
        repeat(ROUNDS) { round ->
            val started = support.start()
            val reference = support.reference(started.intentId)
            TerminalOperationTestSupport.stubCreate(reference, TerminalOperationTestSupport.order(reference))
            val requestId = support.requestId(started.intentId)
            val barrier = CyclicBarrier(2)

            val direct =
                pool.submit<RequestSendOutcome> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    sender.send(requestId)
                }
            val due =
                pool.submit<Unit> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    sender.sendDue()
                }
            val outcome = direct.get(WAIT_SECONDS, TimeUnit.SECONDS)
            due.get(WAIT_SECONDS, TimeUnit.SECONDS)

            withClue("rodada ${round + 1}: $outcome") {
                requestStore.find(requestId)?.status shouldBe ProviderRequestStatus.SENT
                support.creations(reference) shouldBe 1
            }
        }
    }

    @Test
    fun `after a read timeout one order that matches is recorded SENT without a second creation`() {
        val started = support.start()
        val reference = support.reference(started.intentId)
        val requestId = support.requestId(started.intentId)
        uncertainSend(started, reference)

        clock.advance(ONE_MINUTE)
        TerminalOperationTestSupport.stubSearch(reference, TerminalOperationTestSupport.order(reference))

        sender.send(requestId) shouldBe RequestSendOutcome.Sent(ORDER_ID)

        val request = requestStore.find(requestId)
        request?.status shouldBe ProviderRequestStatus.SENT
        request?.remoteRef shouldBe ORDER_ID
        request?.inFlight shouldBe false
        support.creations(reference) shouldBe 1
    }

    @Test
    fun `after a read timeout zero orders resend with the same reference while the intent is open`() {
        val started = support.start()
        val reference = support.reference(started.intentId)
        val requestId = support.requestId(started.intentId)
        uncertainSend(started, reference)

        clock.advance(ONE_MINUTE)
        TerminalOperationTestSupport.stubSearch(reference)
        TerminalOperationTestSupport.stubCreate(reference, TerminalOperationTestSupport.order(reference))

        sender.send(requestId) shouldBe RequestSendOutcome.Sent(ORDER_ID)

        support.creations(reference) shouldBe 2
        FakePspTestServer.server.verify(
            2,
            postRequestedFor(urlEqualTo(ORDERS)).withHeader("X-Idempotency-Key", equalTo(reference)),
        )
    }

    @Test
    fun `two orders or one that does not match resend nothing and keep the mark`() {
        val mismatches =
            listOf(
                "two orders" to { reference: String ->
                    listOf(
                        TerminalOperationTestSupport.order(reference),
                        TerminalOperationTestSupport.order(reference, id = "ORD02"),
                    )
                },
                "another reference" to { _: String ->
                    listOf(TerminalOperationTestSupport.order("z".repeat(REFERENCE_LENGTH)))
                },
                "another terminal" to { reference: String ->
                    listOf(TerminalOperationTestSupport.order(reference, terminal = "OTHER_TERMINAL"))
                },
                "another amount" to { reference: String ->
                    listOf(TerminalOperationTestSupport.order(reference, amount = "51.00"))
                },
            )
        mismatches.forEach { (name, orders) ->
            withClue(name) {
                val started = support.start()
                val reference = support.reference(started.intentId)
                val requestId = support.requestId(started.intentId)
                uncertainSend(started, reference)
                clock.advance(ONE_MINUTE)
                TerminalOperationTestSupport.stubSearch(reference, *orders(reference).toTypedArray())

                sender.send(requestId) shouldBe
                    RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", now() + Duration.ofMinutes(2))

                val request = requestStore.find(requestId)
                request?.status shouldBe ProviderRequestStatus.PENDING
                request?.inFlight shouldBe true
                support.creations(reference) shouldBe 1
            }
        }
    }

    @Test
    fun `an intent that is expired or failed is never resent but an order that matches is still recorded`() {
        listOf("expired", "failed").forEach { closing ->
            withClue(closing) {
                val withOrder = support.start(expiresIn = Duration.ofMinutes(2))
                val withoutOrder = support.start(expiresIn = Duration.ofMinutes(2))
                val orderRef = support.reference(withOrder.intentId)
                val emptyRef = support.reference(withoutOrder.intentId)
                uncertainSend(withOrder, orderRef)
                uncertainSend(withoutOrder, emptyRef)
                if (closing == "failed") {
                    clock.advance(ONE_MINUTE)
                    listOf(withOrder, withoutOrder).forEach { started ->
                        transactions.execute {
                            checkNotNull(intents.intentForUpdate(started.intentId))
                                .markFailed("SMART_POS_DECLINED", now())
                            intents.flush()
                        }
                    }
                } else {
                    clock.advance(Duration.ofMinutes(3))
                }
                TerminalOperationTestSupport.stubSearch(orderRef, TerminalOperationTestSupport.order(orderRef))
                TerminalOperationTestSupport.stubSearch(emptyRef)
                TerminalOperationTestSupport.stubCreate(emptyRef, TerminalOperationTestSupport.order(emptyRef))

                sender.send(support.requestId(withOrder.intentId)) shouldBe RequestSendOutcome.Sent(ORDER_ID)
                sender.send(support.requestId(withoutOrder.intentId)).javaClass shouldBe
                    RequestSendOutcome.Retrying::class.java

                requestStore.find(support.requestId(withoutOrder.intentId))?.status shouldBe
                    ProviderRequestStatus.PENDING
                support.creations(emptyRef) shouldBe 1
                support.creations(orderRef) shouldBe 1
            }
        }
    }

    @Test
    fun `the resend of a marked request whose intent closed after the search keeps the mark and calls nothing`() {
        // A busca achou zero orders com a intenção ainda aberta e, antes do reenvio, a intenção venceu ou foi fechada
        // (a verificação fecha intenções em concorrência com o job): o reenvio não pode limpar a marca.
        listOf("expired", "failed").forEach { closing ->
            withClue(closing) {
                val started = support.start(expiresIn = Duration.ofMinutes(2))
                val reference = support.reference(started.intentId)
                val requestId = support.requestId(started.intentId)
                uncertainSend(started, reference)
                if (closing == "failed") {
                    transactions.execute {
                        checkNotNull(intents.intentForUpdate(started.intentId)).markFailed("SMART_POS_DECLINED", now())
                        intents.flush()
                    }
                } else {
                    clock.advance(Duration.ofMinutes(3))
                }
                val marked = checkNotNull(requestStore.find(requestId))
                marked.inFlight shouldBe true

                val e = shouldThrow<PaymentProviderException> { handler.send(marked) }

                e.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
                support.creations(reference) shouldBe 1
                requestStore.find(requestId)?.inFlight shouldBe true
            }
        }
    }

    /** A criação que passa do prazo de leitura: resultado incerto, a marca fica e a tentativa conta. */
    private fun uncertainSend(
        started: CardIntentView,
        reference: String,
    ) {
        val before = FakePspServed.count("POST", ORDERS)
        TerminalOperationTestSupport.stubCreate(
            reference,
            TerminalOperationTestSupport.order(reference),
            delayMs = PAST_READ_TIMEOUT_DELAY_MS,
        )
        sender.send(support.requestId(started.intentId)) shouldBe
            RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", now() + ONE_MINUTE)
        FakePspServed.await("POST", ORDERS, before + 1)
        requestStore.find(support.requestId(started.intentId))?.inFlight shouldBe true
    }

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val ROUNDS = 5
        const val WAIT_SECONDS = 15L
        const val REFERENCE_LENGTH = 32
        val ONE_MINUTE: Duration = Duration.ofMinutes(1)
    }
}
