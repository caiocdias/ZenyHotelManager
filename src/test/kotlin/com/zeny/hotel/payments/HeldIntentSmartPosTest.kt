package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newOrderId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A resolução da intenção Smart POS segura (E29 do M7, D4, D5, D7 e D10): a confirmação grava a venda pelos dados da
 * consulta ao adquirente, o encerramento só vale com toda order final sem pagamento, a consulta que falha ou que não se
 * entende não grava nada, e nenhuma chamada ao provedor sai antes da aprovação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldIntentSmartPosTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    private val terminal = TerminalCheckTestSupport(payments, jdbc, clock)
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)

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

    private fun MockHttpServletResponse.body(): JsonNode = jsonMapper.readTree(getContentAsString(Charsets.UTF_8))

    private fun MockHttpServletResponse.code(
        status: Int,
        code: String,
    ) {
        withClue(getContentAsString(Charsets.UTF_8)) {
            this.status shouldBe status
            body()["code"].asString() shouldBe code
        }
    }

    /** Uma intenção Smart POS com a order enviada, segura pelo [reason]. */
    private fun heldSent(
        reason: HeldReason = HeldReason.UNKNOWN_STATE,
    ): Pair<TerminalCheckTestSupport.Sent, HeldIntentTestSupport.Intent> {
        val sent = terminal.sent(expiresIn = Duration.ofMinutes(EXPIRES_MINUTES))
        return sent to support.holdTerminal(sent.intentId.value, reason)
    }

    /** Uma intenção Smart POS cuja order nunca foi gravada, segura por `ORDER_NOT_RECORDED`. */
    private fun heldUnrecorded(): Pair<String, HeldIntentTestSupport.Intent> {
        val started = terminal.started(expiresIn = Duration.ofMinutes(EXPIRES_MINUTES))
        val held = support.holdTerminal(started.intentId.value, HeldReason.ORDER_NOT_RECORDED)
        return terminal.reference(started.intentId) to held
    }

    private fun resolved(intent: UUID) =
        assertSoftly {
            support.status(intent) shouldBe "PENDING"
            support.resolutions(intent) shouldBe 0
            support.succeededEvents(intent) shouldBe 0
            support.failedEvents(intent) shouldBe 0
            terminal.cardTransactions(PaymentIntentId(intent)).shouldBeEmpty()
        }

    private fun cancellations(intent: UUID): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM payments.provider_request WHERE payment_intent_id = :id " +
                    "AND operation = 'CANCEL_TERMINAL_OPERATION'",
            ).param("id", intent)
            .query(Long::class.java)
            .single()

    @Test
    fun `lists the three Smart POS reasons`() {
        val manager = support.manager()
        val reasons = HeldReason.entries.filter { it.name in SMART_POS_REASONS }
        val ids = reasons.associateWith { support.holdTerminal(terminal.sent().intentId.value, it).id }

        val response = support.get(manager, "${HeldIntentTestSupport.PATH}?limit=100")

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        val items =
            response
                .body()["items"]
                .values()
                .toList()
                .associateBy { it["intentId"].asString() }
        assertSoftly {
            ids.forEach { (reason, id) ->
                items[id.toString()]?.get("holdReason")?.asString() shouldBe reason.name
                items[id.toString()]?.get("method")?.asString() shouldBe "SMART_POS"
            }
        }
    }

    @Test
    fun `confirmsUnknownStateAndOrderNotRecorded`() {
        val manager = support.manager()
        val cases =
            mapOf(
                "UNKNOWN_STATE" to {
                    val (sent, intent) = heldSent(HeldReason.UNKNOWN_STATE)
                    val paymentId = newPaymentId()
                    terminal.stubOrder(
                        sent.orderId,
                        order(sent.orderId, sent.reference, "processed", payment(paymentId)),
                    )
                    Triple(intent, paymentId, sent.reference)
                },
                "ORDER_NOT_RECORDED" to {
                    val (reference, intent) = heldUnrecorded()
                    val paymentId = newPaymentId()
                    TerminalOperationTestSupport.stubSearch(
                        reference,
                        order(newOrderId(), reference, "processed", payment(paymentId)),
                    )
                    Triple(intent, paymentId, reference)
                },
            )
        cases.forEach { (name, setUp) ->
            withClue(name) {
                val (intent, paymentId, _) = setUp()
                val item = support.cardItem(intent, paymentId)
                support.run(intent, listOf(item))

                val response = support.confirm(manager, intent.id, item.id)

                withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
                val sales = terminal.cardTransactions(PaymentIntentId(intent.id))
                assertSoftly {
                    response.body()["action"].asString() shouldBe "CONFIRMED"
                    response.body()["status"].asString() shouldBe "SUCCEEDED"
                    support.status(intent.id) shouldBe "SUCCEEDED"
                    sales shouldHaveSize 1
                    sales.single().outcome shouldBe CardReportOutcome.RECORDED
                    sales.single().providerPaymentId shouldBe paymentId
                    sales.single().last4 shouldBe "4321"
                    sales.single().authorizationCode shouldBe "A1B2C3"
                    sales.single().nsu shouldBe null
                    support.resolutions(intent.id) shouldBe 1
                    support.succeededEvents(intent.id) shouldBe 1
                    support.fixtures.trail("payments.held-intent.confirm").isNotEmpty() shouldBe true
                }
                // Repetir com outra chave não grava uma segunda venda nem um segundo evento.
                support.confirm(manager, intent.id, item.id).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")
                terminal.cardTransactions(PaymentIntentId(intent.id)) shouldHaveSize 1
                support.succeededEvents(intent.id) shouldBe 1
            }
        }
    }

    @Test
    fun `refusesConfirmationWhenOrderDoesNotMatch`() {
        val manager = support.manager()
        val cases =
            mapOf(
                "MISMATCH com a order de outro valor" to {
                    val (sent, intent) = heldSent(HeldReason.MISMATCH)
                    val paymentId = newPaymentId()
                    terminal.stubOrder(
                        sent.orderId,
                        order(
                            sent.orderId,
                            sent.reference,
                            "processed",
                            payment(paymentId, amount = "51.00"),
                            amount = "51.00",
                        ),
                    )
                    intent to paymentId
                },
                "UNKNOWN_STATE com outro pagamento na order" to {
                    val (sent, intent) = heldSent(HeldReason.UNKNOWN_STATE)
                    terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
                    intent to newPaymentId()
                },
                "UNKNOWN_STATE com a order ainda pendente" to {
                    val (sent, intent) = heldSent(HeldReason.UNKNOWN_STATE)
                    terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
                    intent to newPaymentId()
                },
                "ORDER_NOT_RECORDED com duas orders" to {
                    val (reference, intent) = heldUnrecorded()
                    val paymentId = newPaymentId()
                    TerminalOperationTestSupport.stubSearch(
                        reference,
                        order(newOrderId(), reference, "processed", payment(paymentId)),
                        order(newOrderId(), reference, "processed", payment()),
                    )
                    intent to paymentId
                },
                "ORDER_NOT_RECORDED sem order" to {
                    val (reference, intent) = heldUnrecorded()
                    TerminalOperationTestSupport.stubSearch(reference)
                    intent to newPaymentId()
                },
            )
        cases.forEach { (name, setUp) ->
            withClue(name) {
                val (intent, paymentId) = setUp()
                val item = support.cardItem(intent, paymentId)
                support.run(intent, listOf(item))

                support.confirm(manager, intent.id, item.id).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

                resolved(intent.id)
            }
        }
    }

    @Test
    fun `consultationFailureWritesNothing`() {
        val manager = support.manager()
        val failures =
            mapOf(
                "500" to { orderId: String ->
                    FakePspTestServer.server.stubFor(
                        get(urlEqualTo("$ORDERS/$orderId")).willReturn(aResponse().withStatus(SERVER_ERROR)),
                    )
                },
                "timeout" to { orderId: String ->
                    FakePspTestServer.server.stubFor(
                        get(urlEqualTo("$ORDERS/$orderId")).willReturn(
                            aResponse().withStatus(OK).withFixedDelay(TIMEOUT_DELAY_MS).withBody("{}"),
                        ),
                    )
                },
            )
        failures.forEach { (name, stub) ->
            withClue(name) {
                val (sent, intent) = heldSent()
                val paymentId = newPaymentId()
                stub(sent.orderId)
                val item = support.cardItem(intent, paymentId)
                support.run(intent, listOf(item))
                val none = support.run(intent)

                support.confirm(manager, intent.id, item.id).code(BAD_GATEWAY, "HELD_INTENT_CONSULTATION_FAILED")
                resolved(intent.id)
                support.close(manager, intent.id, none).code(BAD_GATEWAY, "HELD_INTENT_CONSULTATION_FAILED")
                resolved(intent.id)
                cancellations(intent.id) shouldBe 0
            }
        }
    }

    @Test
    fun `closesOnlyWithFinalOrders`() {
        val manager = support.manager()
        val finals = listOf("canceled", "expired", "failed")
        finals.forEach { status ->
            withClue(status) {
                val (sent, intent) = heldSent(HeldReason.UNKNOWN_STATE)
                terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, status))
                val run = support.run(intent)

                val response = support.close(manager, intent.id, run)

                withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
                assertSoftly {
                    response.body()["action"].asString() shouldBe "CLOSED"
                    support.status(intent.id) shouldBe "FAILED"
                    support.failedEvents(intent.id) shouldBe 1
                    support.resolutions(intent.id) shouldBe 1
                    cancellations(intent.id) shouldBe 0
                }
            }
        }
        // Sem order gravada: toda order achada pela referência (nenhuma, ou só finais) é final.
        val (reference, unrecorded) = heldUnrecorded()
        TerminalOperationTestSupport.stubSearch(reference, order(newOrderId(), reference, "canceled"))
        support.close(manager, unrecorded.id, support.run(unrecorded)).status shouldBe OK
        support.status(unrecorded.id) shouldBe "FAILED"

        val open =
            mapOf(
                "pendente" to { orderId: String, reference: String -> order(orderId, reference, "at_terminal") },
                "aprovada que casa" to { orderId: String, reference: String ->
                    order(orderId, reference, "processed", payment())
                },
            )
        open.forEach { (name, body) ->
            withClue(name) {
                val (sent, intent) = heldSent(HeldReason.MISMATCH)
                terminal.stubOrder(sent.orderId, body(sent.orderId, sent.reference))

                support
                    .close(
                        manager,
                        intent.id,
                        support.run(intent),
                    ).code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

                resolved(intent.id)
                cancellations(intent.id) shouldBe 0
            }
        }
    }

    @Test
    fun `an empty search proves the closure of the unrecorded intent`() {
        val (reference, intent) = heldUnrecorded()
        TerminalOperationTestSupport.stubSearch(reference)

        val response = support.close(support.manager(), intent.id, support.run(intent))

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        support.status(intent.id) shouldBe "FAILED"
        cancellations(intent.id) shouldBe 0
    }

    @Test
    fun `a card item that pays the intent refuses the closure even with a canceled order`() {
        val (sent, intent) = heldSent()
        terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "canceled"))
        val run = support.run(intent, listOf(support.cardItem(intent, newPaymentId())))

        support.close(support.manager(), intent.id, run).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        resolved(intent.id)
    }

    @Test
    fun `the closure window ends strictly after the expiry plus the smart pos margin`() {
        val manager = support.manager()
        val margin = maxOf(properties.reconciliation.edgeTolerance, properties.smartPos.expiryGrace)
        val micro = Duration.of(1, ChronoUnit.MICROS)
        val ends =
            mapOf(
                "before" to (micro.negated() to UNPROCESSABLE),
                "exactly at" to (Duration.ZERO to UNPROCESSABLE),
                "after" to (micro to OK),
            )
        ends.forEach { (name, case) ->
            withClue(name) {
                val (sent, intent) = heldSent()
                terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "canceled"))
                val run = support.runWindow(intent, intent.createdAt, intent.expiresAt + margin + case.first)

                val response = support.close(manager, intent.id, run)

                response.status shouldBe case.second
                if (case.second == OK) support.status(intent.id) shouldBe "FAILED" else resolved(intent.id)
            }
        }
    }

    @Test
    fun `consultationWithPanLikeIdIsRefused`(output: CapturedOutput) {
        val manager = support.manager()
        val (sent, intent) = heldSent()
        terminal.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(TerminalCheckTestSupport.TEST_PAN)),
        )
        val item = support.cardItem(intent, newPaymentId())
        support.run(intent, listOf(item))
        val none = support.run(intent)

        val confirmation = support.confirm(manager, intent.id, item.id)
        val closure = support.close(manager, intent.id, none)

        confirmation.code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        closure.code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")
        resolved(intent.id)
        assertSoftly {
            confirmation.getContentAsString(Charsets.UTF_8) shouldNotContain TerminalCheckTestSupport.TEST_PAN
            closure.getContentAsString(Charsets.UTF_8) shouldNotContain TerminalCheckTestSupport.TEST_PAN
            output.all shouldNotContain TerminalCheckTestSupport.TEST_PAN
        }
    }

    @Test
    fun `noProviderCallBeforeApproval`() {
        val finance = support.finance()
        val (sent, intent) = heldSent()
        val paymentId = newPaymentId()
        terminal.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment(paymentId)))
        val item = support.cardItem(intent, paymentId)
        support.run(intent, listOf(item))
        val none = support.run(intent)
        FakePspTestServer.server.resetRequests()

        support.confirm(finance, intent.id, item.id).code(FORBIDDEN, "APPROVAL_REQUIRED")
        support.close(finance, intent.id, none).code(FORBIDDEN, "APPROVAL_REQUIRED")

        assertSoftly {
            FakePspTestServer.server.allServeEvents.shouldBeEmpty()
            resolved(intent.id)
        }
    }

    private companion object {
        const val OK = 200
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val SERVER_ERROR = 500
        const val BAD_GATEWAY = 502
        const val TIMEOUT_DELAY_MS = 5_000
        const val EXPIRES_MINUTES = 30L
        val SMART_POS_REASONS = setOf("MISMATCH", "UNKNOWN_STATE", "ORDER_NOT_RECORDED")
    }
}
