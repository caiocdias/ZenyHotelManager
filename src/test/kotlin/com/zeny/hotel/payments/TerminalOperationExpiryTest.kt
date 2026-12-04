package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newOrderId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.CardPayments
import com.zeny.hotel.payments.application.PaymentConfirmations
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A expiração com prova e o aprovado tardio da operação de terminal (D6 e Review Focus 2 da E18 do M7), com o relógio
 * controlado e o job (`checkDue`) com o polling ligado e desligado, sem aviso nenhum: a order consultada ainda pendente
 * além da margem vence; a nunca enviada vence sem consulta; a marcada sem `SENT` vence só com a busca vazia, e a busca
 * que acha a order a grava e confirma (aprovada) ou vence com ela gravada (pendente); o aprovado depois de vencida é
 * uma divergência gravada uma vez, sem pagamento; outro pagamento aprovado na mesma order depois de confirmada também;
 * a order final sem pagamento depois de vencida para as consultas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalOperationExpiryTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val requests: PaymentProviderRequestStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val operations: TerminalOperationStore,
    @Autowired private val cards: CardPayments,
    @Autowired private val confirmations: PaymentConfirmations,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val providers: PaymentProviders,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val refunds: PaymentRefundStore,
) : FakePspIntegrationTest() {
    private val support = TerminalCheckTestSupport(payments, jdbc, clock)

    /** A mesma verificação com o polling desligado: o job só pega as avisadas, as vencidas e as do aprovado tardio. */
    private val withoutPolling by lazy {
        TerminalOperationChecks(
            intents,
            operations,
            requests,
            cards,
            confirmations,
            expirations,
            sender,
            providers,
            connections,
            properties.copy(smartPos = properties.smartPos.copy(pollingEnabled = false)),
            clock as Clock,
            transactionManager,
            refunds,
        )
    }

    private fun modes() = listOf("polling ligado" to checks, "polling desligado" to withoutPolling)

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

    @Test
    fun `a sent operation still pending expires only beyond the grace, in both modes`() {
        modes().forEach { (mode, job) ->
            withClue(mode) {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
                clock.advance(Duration.ofMinutes(2))
                due(sent.intentId)

                job.checkDue().checked shouldBe 1
                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING

                clock.advance(Duration.ofMinutes(2))
                due(sent.intentId)

                job.checkDue().expired shouldBe 1
                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
                support.row(sent.intentId).lastFinal shouldBe false
                support.queries(sent.orderId) shouldBe 2
            }
        }
    }

    @Test
    fun `an operation never sent expires without a query, in both modes`() {
        modes().forEach { (mode, job) ->
            withClue(mode) {
                val started = support.started(expiresIn = Duration.ofMinutes(1))
                failRequestLocally(started.intentId)
                clock.advance(Duration.ofMinutes(4))
                due(started.intentId)

                job.checkDue().expired shouldBe 1

                support.intent(started.intentId).status shouldBe PaymentIntentStatus.EXPIRED
                FakePspServed.total() shouldBe 0
                support.row(started.intentId).lastFinal shouldBe null
            }
        }
    }

    @Test
    fun `a marked operation never sent expires only when the search finds no order`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(1))
        TerminalOperationTestSupport.stubSearch(marked.reference)

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.NotApplicable
        support.searches(marked.reference) shouldBe 0
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING

        clock.advance(Duration.ofMinutes(3))

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Expired

        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.EXPIRED
        requests.find(support.requestId(marked.intentId))?.status shouldBe ProviderRequestStatus.PENDING
        support.row(marked.intentId).lastFinal shouldBe null
    }

    @Test
    fun `a marked operation whose search finds the approved order records it and confirms`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(
            marked.reference,
            order(marked.orderId, marked.reference, "processed", payment()),
        )

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Confirmed

        val request = requests.find(support.requestId(marked.intentId))
        request?.status shouldBe ProviderRequestStatus.SENT
        request?.remoteRef shouldBe marked.orderId
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.cardTransactions(marked.intentId).single().outcome shouldBe CardReportOutcome.RECORDED
        support.publications(marked.intentId) shouldBe 1
        support.creations(marked.reference) shouldBe 1
    }

    @Test
    fun `a marked operation whose search finds a pending order records it and expires, then sees the late approval`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(
            marked.reference,
            order(marked.orderId, marked.reference, "at_terminal"),
        )

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Expired

        requests.find(support.requestId(marked.intentId))?.remoteRef shouldBe marked.orderId
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.EXPIRED
        support.row(marked.intentId).lastFinal shouldBe false

        support.stubOrder(marked.orderId, order(marked.orderId, marked.reference, "processed", payment()))
        due(marked.intentId)

        withoutPolling.checkDue().checked shouldBe 1

        support.discrepancyKinds(marked.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
        support.publications(marked.intentId) shouldBe 0
    }

    @Test
    fun `an approval seen only by polling after the intent expired is a discrepancy recorded once, in both modes`() {
        modes().forEach { (mode, job) ->
            withClue(mode) {
                val sent = expiredWithOrder()
                support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
                due(sent.intentId)

                job.checkDue().checked shouldBe 1

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
                val sale = support.cardTransactions(sent.intentId).single()
                sale.outcome shouldBe CardReportOutcome.DISCREPANCY
                sale.source shouldBe CardTransactionSource.PROVIDER
                support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
                support.publications(sent.intentId) shouldBe 0

                // A order aprovada é final: o job deixa de consultá-la, e a verificação repetida não grava de novo.
                due(sent.intentId)
                job.checkDue().checked shouldBe 0
                checks.check(sent.intentId)
                support.cardTransactions(sent.intentId).size shouldBe 1
                support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
            }
        }
    }

    @Test
    fun `another payment approved in the same order after success is found by polling alone, in both modes`() {
        modes().forEach { (mode, job) ->
            withClue(mode) {
                val sent = support.sent()
                support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
                // A confirmação vem pela verificação (com o polling desligado, a pendente não vencida só pelo aviso).
                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
                support.stubOrder(
                    sent.orderId,
                    order(sent.orderId, sent.reference, "processed", payment(newPaymentId())),
                )
                due(sent.intentId)

                // Sem aviso nenhum: o job escolhe a intenção confirmada dentro da janela e acha o outro pagamento.
                job.checkDue().checked shouldBe 1

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
                support.cardTransactions(sent.intentId).map { it.outcome } shouldBe
                    listOf(CardReportOutcome.RECORDED, CardReportOutcome.DISCREPANCY)
                support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
                support.publications(sent.intentId) shouldBe 1
                // A intenção confirmada é consultada só na cadência máxima.
                support.row(sent.intentId).nextCheckAt shouldBe support.now() + Duration.ofMinutes(30)

                // De novo: nada gravado outra vez, nenhum segundo evento.
                due(sent.intentId)
                job.checkDue().checked shouldBe 1
                support.cardTransactions(sent.intentId).size shouldBe 2
                support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
                support.publications(sent.intentId) shouldBe 1
            }
        }
    }

    @Test
    fun `a succeeded intent is no longer queried beyond the late notice window`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
        clock.advance(Duration.ofDays(1).plusMinutes(1))
        due(sent.intentId)

        checks.checkDue().checked shouldBe 0
        withoutPolling.checkDue().checked shouldBe 0
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.NotApplicable
        support.queries(sent.orderId) shouldBe 1
    }

    @Test
    fun `a failed search keeps an unknown answer from expiring and holds it only after the validity and the window`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        // Uma order que não se entende faz a busca inteira falhar fechado (UNKNOWN_OUTCOME).
        TerminalOperationTestSupport.stubSearch(marked.reference, order(marked.orderId, marked.reference, "whatever"))

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.row(marked.intentId).nextCheckAt shouldBe support.now() + Duration.ofMinutes(30)

        clock.advance(Duration.ofDays(1))

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        support.row(marked.intentId).heldReason shouldBe "UNKNOWN_STATE"
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `an approved order found while the request reconciliation is taken by another waits and confirms later`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        // Outra execução tomou a conciliação do pedido agora: o envio volta sem gravar a order, de passagem.
        jdbc
            .sql(
                "UPDATE payments.provider_request SET claim_token = :token, claimed_until = :until " +
                    "WHERE payment_intent_id = :id",
            ).param("token", UUID.randomUUID())
            .param("until", Timestamp.from(support.now() + Duration.ofMinutes(10)))
            .param("id", marked.intentId.value)
            .update() shouldBe 1
        TerminalOperationTestSupport.stubSearch(
            marked.reference,
            order(marked.orderId, marked.reference, "processed", payment()),
        )

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.StillPending

        support.row(marked.intentId).heldReason shouldBe null
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
        requests.find(support.requestId(marked.intentId))?.status shouldBe ProviderRequestStatus.PENDING

        // Liberada a tomada, a verificação seguinte grava a order e confirma.
        jdbc
            .sql(
                "UPDATE payments.provider_request SET claim_token = NULL, claimed_until = NULL " +
                    "WHERE payment_intent_id = :id",
            ).param("id", marked.intentId.value)
            .update() shouldBe 1

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Confirmed

        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.cardTransactions(marked.intentId).single().outcome shouldBe CardReportOutcome.RECORDED
    }

    @Test
    fun `when the request records another order id than the one found, the recorded order is queried`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        val recordedId = TerminalCheckTestSupport.newOrderId()
        // A nossa busca acha uma order; a da conciliação do pedido, logo depois, acha outra (e é ela que fica gravada).
        listOf(marked.orderId to SEARCH_STARTED, recordedId to SEARCH_SECOND).forEach { (id, state) ->
            FakePspTestServer.server.stubFor(
                get(urlEqualTo("$ORDERS?external_reference=${marked.reference}"))
                    .inScenario(SEARCH_SCENARIO)
                    .whenScenarioStateIs(state)
                    .willSetStateTo(SEARCH_SECOND)
                    .willReturn(
                        aResponse()
                            .withHeader("Content-Type", "application/json")
                            .withBody("""{"data":[${order(id, marked.reference, "at_terminal")}]}"""),
                    ),
            )
        }
        support.stubOrder(recordedId, order(recordedId, marked.reference, "processed", payment()))

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Confirmed

        requests.find(support.requestId(marked.intentId))?.remoteRef shouldBe recordedId
        support.row(marked.intentId).heldReason shouldBe null
        support.queries(recordedId) shouldBe 1
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `an approved order found for a request that can no longer record it holds the intent`() {
        val marked = markedWithoutSent()
        // As tentativas do pedido se esgotaram com a marca: a conciliação só toma pedido pendente.
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME', " +
                    "claim_token = NULL, claimed_until = NULL WHERE payment_intent_id = :id",
            ).param("id", marked.intentId.value)
            .update() shouldBe 1
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(
            marked.reference,
            order(marked.orderId, marked.reference, "processed", payment()),
        )

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.ORDER_NOT_RECORDED)

        support.row(marked.intentId).heldReason shouldBe "ORDER_NOT_RECORDED"
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.cardTransactions(marked.intentId).shouldBeEmpty()
        support.publications(marked.intentId) shouldBe 0
        payments.terminalOperation(marked.intentId)?.held shouldBe true
    }

    @Test
    fun `an order found for a dismissed or exhausted marked request holds the intent whatever its state`() {
        val cases =
            mapOf(
                "dispensado, order aprovada" to
                    Triple(
                        listOf("status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME'", "status = 'DISMISSED'"),
                        "processed",
                        true,
                    ),
                "esgotado, order pendente" to
                    Triple(listOf("status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME'"), "at_terminal", false),
                "esgotado, order recusada" to
                    Triple(listOf("status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME'"), "failed", false),
            )
        cases.forEach { (name, case) ->
            val (changes, status, approved) = case
            withClue(name) {
                val marked = markedWithoutSent()
                changes.forEach { change ->
                    jdbc
                        .sql(
                            "UPDATE payments.provider_request SET $change, claim_token = NULL, claimed_until = NULL " +
                                "WHERE payment_intent_id = :id",
                        ).param("id", marked.intentId.value)
                        .update() shouldBe 1
                }
                requests.find(support.requestId(marked.intentId))?.inFlight shouldBe true
                clock.advance(Duration.ofMinutes(4))
                val orderPayments = if (approved) arrayOf(payment()) else emptyArray()
                TerminalOperationTestSupport.stubSearch(
                    marked.reference,
                    order(marked.orderId, marked.reference, status, *orderPayments),
                )

                checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.ORDER_NOT_RECORDED)

                support.row(marked.intentId).heldReason shouldBe "ORDER_NOT_RECORDED"
                support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(marked.intentId).shouldBeEmpty()
                payments.terminalOperation(marked.intentId)?.held shouldBe true
            }
        }
    }

    @Test
    fun `a second processed payment in the order of a succeeded intent is held at the end of the window`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
        // Dois pagamentos processed na mesma order: a resposta não se entende (UNKNOWN_OUTCOME).
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(), payment(newPaymentId())),
        )
        clock.advance(Duration.ofHours(22))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.intentId).heldReason shouldBe null

        clock.advance(Duration.ofMinutes(70))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        support.row(sent.intentId).heldReason shouldBe "UNKNOWN_STATE"
        payments.terminalOperation(sent.intentId)?.held shouldBe true
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.cardTransactions(sent.intentId).size shouldBe 1
        support.publications(sent.intentId) shouldBe 1
    }

    @Test
    fun `a refunded order seen after the intent expired is held at the end of the late notice window`() {
        val sent = expiredWithOrder()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "refunded", payment()))
        clock.advance(Duration.ofHours(22))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.intentId).heldReason shouldBe null

        clock.advance(Duration.ofMinutes(70))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        payments.terminalOperation(sent.intentId)?.held shouldBe true
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
        support.cardTransactions(sent.intentId).shouldBeEmpty()
    }

    @Test
    fun `an unknown answer holds a succeeded intent from two cadences before the end of the window`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(), payment(newPaymentId())),
        )
        // A zona começa em fim da janela - 2 x 30 min: uma consulta cai nela mesmo com a cadência atrasada pelo job.
        clock.advance(Duration.ofHours(22) + Duration.ofMinutes(59))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.intentId).heldReason shouldBe null

        clock.advance(Duration.ofMinutes(20))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)
        support.row(sent.intentId).heldReason shouldBe "UNKNOWN_STATE"
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `an unknown answer holds an expired intent from two cadences before the end of the window`() {
        val sent = expiredWithOrder()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "refunded", payment()))
        clock.advance(Duration.ofHours(22) + Duration.ofMinutes(59))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.intentId).heldReason shouldBe null

        clock.advance(Duration.ofMinutes(20))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
    }

    @Test
    fun `an exhausted request whose search finds two orders or one that does not match holds the intent`() {
        val cases =
            mapOf(
                "duas orders" to { m: TerminalCheckTestSupport.Sent ->
                    arrayOf(
                        order(m.orderId, m.reference, "at_terminal"),
                        order(newOrderId(), m.reference, "at_terminal"),
                    )
                },
                "uma order de outro valor" to { m: TerminalCheckTestSupport.Sent ->
                    arrayOf(order(m.orderId, m.reference, "at_terminal", amount = "51.00"))
                },
            )
        cases.forEach { (name, found) ->
            withClue(name) {
                val marked = markedWithoutSent()
                exhaustRequest(marked)
                clock.advance(Duration.ofMinutes(4))
                TerminalOperationTestSupport.stubSearch(marked.reference, *found(marked))

                checks.check(marked.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.ORDER_NOT_RECORDED)

                support.row(marked.intentId).heldReason shouldBe "ORDER_NOT_RECORDED"
                support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(marked.intentId).shouldBeEmpty()
                payments.terminalOperation(marked.intentId)?.held shouldBe true
            }
        }
    }

    @Test
    fun `a pending request whose search finds two orders keeps waiting without holding`() {
        val marked = markedWithoutSent()
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(
            marked.reference,
            order(marked.orderId, marked.reference, "at_terminal"),
            order(newOrderId(), marked.reference, "at_terminal"),
        )

        checks.check(marked.intentId) shouldBe TerminalCheckOutcome.StillPending

        support.row(marked.intentId).heldReason shouldBe null
        support.intent(marked.intentId).status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `a retry during an ambiguous search of an exhausted request keeps waiting without holding`() {
        val marked = markedWithoutSent()
        exhaustRequest(marked)
        clock.advance(Duration.ofMinutes(4))
        val orders =
            listOf(
                order(marked.orderId, marked.reference, "at_terminal"),
                order(newOrderId(), marked.reference, "at_terminal"),
            )
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS?external_reference=${marked.reference}")).willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("""{"data":[${orders.joinToString(",")}]}""")
                    .withFixedDelay(IN_AIR_DELAY_MS),
            ),
        )
        val pool = Executors.newSingleThreadExecutor()
        try {
            val check = pool.submit<TerminalCheckOutcome> { checks.check(marked.intentId) }
            // A busca está no ar: o operador repete o pedido esgotado (a transição do `retry`).
            await().atMost(Duration.ofSeconds(AWAIT_SECONDS)).until { support.searches(marked.reference) == 1 }
            jdbc
                .sql(
                    "UPDATE payments.provider_request SET status = 'PENDING', attempts = 0, last_failure = NULL, " +
                        "next_attempt_at = now() WHERE payment_intent_id = :id",
                ).param("id", marked.intentId.value)
                .update() shouldBe 1

            check.get(AWAIT_SECONDS, TimeUnit.SECONDS) shouldBe TerminalCheckOutcome.StillPending
        } finally {
            pool.shutdownNow()
        }

        support.row(marked.intentId).heldReason shouldBe null
        payments.terminalOperation(marked.intentId)?.held shouldBe false
    }

    @Test
    fun `a final order without payment after the intent expired stops the queries, in both modes`() {
        modes().forEach { (mode, job) ->
            withClue(mode) {
                val sent = expiredWithOrder()
                support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "canceled"))
                due(sent.intentId)

                job.checkDue().checked shouldBe 1

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
                support.cardTransactions(sent.intentId).shouldBeEmpty()
                support.row(sent.intentId).lastFinal shouldBe true
                due(sent.intentId)
                job.checkDue().checked shouldBe 0
            }
        }
    }

    @Test
    fun `an expired intent is no longer queried for a late approval beyond the late notice window`() {
        val sent = expiredWithOrder()
        clock.advance(Duration.ofDays(1).plusMinutes(1))
        due(sent.intentId)

        checks.checkDue().checked shouldBe 0
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.NotApplicable
        support.queries(sent.orderId) shouldBe 1
    }

    /** Enviada, consultada ainda pendente e vencida além da margem: a order ficou gravada, não final. */
    @Test
    fun `the hold for an order not recorded only writes while the request is exhausted at the time of the write`() {
        val marked = markedWithoutSent()
        val requestId = support.requestId(marked.intentId)
        val writes = TransactionTemplate(transactionManager)
        // O pedido marcado ainda pendente: um `retry` do operador entre a releitura e a escrita o deixa assim.
        writes.execute {
            operations.hold(marked.intentId, TerminalHoldReason.ORDER_NOT_RECORDED, exhaustedRequest = requestId)
        } shouldBe false
        support.row(marked.intentId).heldReason shouldBe null

        exhaustRequest(marked)

        writes.execute {
            operations.hold(marked.intentId, TerminalHoldReason.ORDER_NOT_RECORDED, exhaustedRequest = requestId)
        } shouldBe true
        support.row(marked.intentId).heldReason shouldBe "ORDER_NOT_RECORDED"
    }

    private fun expiredWithOrder(): TerminalCheckTestSupport.Sent {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
        clock.advance(Duration.ofMinutes(4))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        return sent
    }

    /** A criação que passa do prazo de leitura: o pedido fica marcado, nunca `SENT`. */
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
        requests.find(support.requestId(started.intentId))?.inFlight shouldBe true
        return TerminalCheckTestSupport.Sent(started.intentId, reference, orderId)
    }

    /** As tentativas do pedido se esgotaram com a marca: a conciliação só toma pedido pendente. */
    private fun exhaustRequest(marked: TerminalCheckTestSupport.Sent) {
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME', " +
                    "claim_token = NULL, claimed_until = NULL WHERE payment_intent_id = :id",
            ).param("id", marked.intentId.value)
            .update() shouldBe 1
    }

    private fun failRequestLocally(intentId: PaymentIntentId) {
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'CAPABILITY_MISSING' " +
                    "WHERE payment_intent_id = :id",
            ).param("id", intentId.value)
            .update() shouldBe 1
    }

    /** Só a intenção [id] devida agora, as do banco compartilhado fora da vez. */
    private fun due(id: PaymentIntentId) {
        support.parkOthers(id)
        support.dueNow(id)
    }

    private companion object {
        const val SEARCH_SCENARIO = "busca da order"
        const val AWAIT_SECONDS = 10L
        const val SEARCH_STARTED = Scenario.STARTED
        const val SEARCH_SECOND = "segunda busca"
    }
}
