package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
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

/**
 * A confirmação da pré-autorização Smart POS segura (E30 do M7): a consulta nova mostra a order autorizada (a pendente
 * vira `AUTHORIZED`; a autorizada com a captura que não aconteceu segue `AUTHORIZED`, com a captura pendente falha,
 * e aceita nova captura) ou capturada pela nossa captura, provada pelo item da conciliação (a pré-autorização vira
 * `CAPTURED` e o `PaymentSucceeded` do capturado sai uma vez). O que não casa não grava nada.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldCardAuthorizationConfirmationTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
    @Autowired checks: TerminalAuthorizationChecks,
) : FakePspIntegrationTest() {
    private val held =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)
    private val support = HeldCardAuthorizationTestSupport(held, jdbc, store)
    private val captures = CardCaptureSmartPosTestSupport(payments, jdbc, checks)
    private val authorizations = captures.authorizations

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

    private fun MockHttpServletResponse.ok() = withClue(getContentAsString(Charsets.UTF_8)) { status shouldBe OK }

    /** Uma pré-autorização aprovada e com a captura de [CardCaptureSmartPosTestSupport.CAPTURED] pendente, segura. */
    private fun heldCapture(): Pair<CardCaptureSmartPosTestSupport.Authorized, CardIntentView> {
        val authorized = captures.authorized()
        val capture = captures.capture(authorized)
        support.hold(authorized.id, "UNKNOWN_STATE")
        return authorized to capture
    }

    @Test
    fun `confirms the pending one as authorized when the order is authorized`() {
        val sent = authorizations.sent()
        support.hold(sent.id, "UNKNOWN_STATE")
        val paymentId = newPaymentId()
        authorizations.stubOrder(
            sent.orderId,
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(paymentId)),
        )
        val run = support.run(support.authorizationOf(sent.id))

        val response = support.confirm(held.manager(), sent.id, run)

        response.ok()
        assertSoftly {
            response.body()["action"].asString() shouldBe "CONFIRMED"
            response.body()["status"].asString() shouldBe "AUTHORIZED"
            authorizations.statusOf(sent.id) shouldBe "AUTHORIZED"
            authorizations.approval(sent.id).providerPaymentId shouldBe paymentId
            support.heldReason(sent.id) shouldBe null
            support.resolutions(sent.id) shouldBe 1
            held.fixtures.trail("payments.held-card-authorization.confirm").isNotEmpty() shouldBe true
        }
        // Já não segura: a captura é aceita.
        payments.startCardCapture(sent.id, Money.of("10.00"), CardCaptureSmartPosTestSupport.CAPTURE_PURPOSE)
    }

    @Test
    fun `confirms the authorized one, fails the capture that never happened and accepts a new capture`() {
        val (authorized, capture) = heldCapture()
        authorizations.stubOrder(authorized.orderId, captures.stillAuthorizedOrder(authorized))
        val run = support.run(support.authorizationOf(authorized.id))

        val response = support.confirm(held.manager(), authorized.id, run)

        response.ok()
        assertSoftly {
            response.body()["status"].asString() shouldBe "AUTHORIZED"
            authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
            support.intentStatus(capture.intentId) shouldBe ("FAILED" to "HELD_CARD_AUTHORIZATION_RESOLVED")
            held.failedEvents(capture.intentId.value) shouldBe 1
            support.heldReason(authorized.id) shouldBe null
        }
        captures.capture(authorized).status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `confirms the capture proven by the reconciliation item once`() {
        val (authorized, capture) = heldCapture()
        authorizations.stubOrder(authorized.orderId, captures.capturedOrder(authorized))
        val auth = support.authorizationOf(authorized.id)
        val item = support.cardItem(auth, authorized.paymentId, amount = CardCaptureSmartPosTestSupport.CAPTURED)
        val run = support.run(auth, listOf(item))

        val response = support.confirm(held.manager(), authorized.id, run, item.id)

        response.ok()
        assertSoftly {
            response.body()["status"].asString() shouldBe "CAPTURED"
            authorizations.statusOf(authorized.id) shouldBe "CAPTURED"
            captures.capturedAndReleased(authorized.id) shouldBe
                (Money.of(CardCaptureSmartPosTestSupport.CAPTURED) to Money.of("200.00"))
            support.intentStatus(capture.intentId) shouldBe ("SUCCEEDED" to null)
            held.succeededEvents(capture.intentId.value) shouldBe 1
            support.heldReason(authorized.id) shouldBe null
        }
        support
            .confirm(held.manager(), authorized.id, run, item.id)
            .code(UNPROCESSABLE, "CARD_AUTHORIZATION_NOT_HELD")
        held.succeededEvents(capture.intentId.value) shouldBe 1
    }

    @Test
    @Suppress("LongMethod") // um caso por recusa, todos com a mesma conferência
    fun `refuses what the order or the proof does not show and changes nothing`() {
        val manager = held.manager()
        val cases =
            mapOf<String, () -> Pair<CardAuthorizationId, MockHttpServletResponse>>(
                "captura sem item" to {
                    val (authorized, _) = heldCapture()
                    authorizations.stubOrder(authorized.orderId, captures.capturedOrder(authorized))
                    authorized.id to
                        support.confirm(manager, authorized.id, support.run(support.authorizationOf(authorized.id)))
                },
                "item de outro valor" to {
                    val (authorized, _) = heldCapture()
                    authorizations.stubOrder(authorized.orderId, captures.capturedOrder(authorized))
                    val auth = support.authorizationOf(authorized.id)
                    val item = support.cardItem(auth, authorized.paymentId, amount = "299.00")
                    authorized.id to support.confirm(manager, authorized.id, support.run(auth, listOf(item)), item.id)
                },
                "capturada com outro pagamento" to {
                    val (authorized, _) = heldCapture()
                    val other = newPaymentId()
                    authorizations.stubOrder(authorized.orderId, captures.capturedOrder(authorized, paymentId = other))
                    val auth = support.authorizationOf(authorized.id)
                    val item = support.cardItem(auth, other, amount = CardCaptureSmartPosTestSupport.CAPTURED)
                    authorized.id to support.confirm(manager, authorized.id, support.run(auth, listOf(item)), item.id)
                },
                "autorizada com transação da nossa referência" to {
                    val sent = authorizations.sent()
                    support.hold(sent.id, "UNKNOWN_STATE")
                    authorizations.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
                    val auth = support.authorizationOf(sent.id)
                    val run = support.run(auth, listOf(support.cardItem(auth, newPaymentId())))
                    sent.id to support.confirm(manager, sent.id, run)
                },
                "order cancelada" to {
                    val sent = authorizations.sent()
                    support.hold(sent.id, "UNKNOWN_STATE")
                    authorizations.stubOrder(
                        sent.orderId,
                        order(sent.reference, status = "canceled", id = sent.orderId),
                    )
                    sent.id to support.confirm(manager, sent.id, support.run(support.authorizationOf(sent.id)))
                },
                "order não gravada" to {
                    val id = authorizations.start()
                    support.hold(id, "ORDER_NOT_RECORDED")
                    val reference = authorizations.reference(id)
                    TerminalOperationTestSupport.stubSearch(reference, authorizedOrder(reference))
                    id to support.confirm(manager, id, support.run(support.authorizationOf(id)))
                },
            )
        cases.forEach { (name, call) ->
            withClue(name) {
                val (id, response) = call()
                response.code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
                assertSoftly {
                    support.heldReason(id) shouldBe
                        (if (name == "order não gravada") "ORDER_NOT_RECORDED" else "UNKNOWN_STATE")
                    support.resolutions(id) shouldBe 0
                }
            }
        }
    }

    @Test
    fun `refuses to confirm while the order is pending or the release is stuck`() {
        val manager = held.manager()
        val pending = authorizations.sent()
        support.hold(pending.id, "UNKNOWN_STATE")
        authorizations.stubOrder(
            pending.orderId,
            order(pending.reference, status = "at_terminal", id = pending.orderId),
        )

        support
            .confirm(manager, pending.id, support.run(support.authorizationOf(pending.id)))
            .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        val authorized = captures.authorized()
        payments.releaseCardAuthorization(authorized.id)
        support.hold(authorized.id, "UNKNOWN_STATE")
        authorizations.stubOrder(authorized.orderId, captures.stillAuthorizedOrder(authorized))

        support
            .confirm(manager, authorized.id, support.run(support.authorizationOf(authorized.id)))
            .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")
        assertSoftly {
            authorizations.statusOf(pending.id) shouldBe "PENDING"
            authorizations.statusOf(authorized.id) shouldBe "AUTHORIZED"
            support.resolutions(pending.id) shouldBe 0
            support.resolutions(authorized.id) shouldBe 0
        }
    }

    @Test
    fun `a failed consultation answers 502 and writes nothing`() {
        val manager = held.manager()
        val sent = authorizations.sent()
        support.hold(sent.id, "UNKNOWN_STATE")
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${TerminalOperationTestSupport.ORDERS}/${sent.orderId}"))
                .willReturn(aResponse().withStatus(SERVER_ERROR)),
        )
        val run = support.run(support.authorizationOf(sent.id))

        support.confirm(manager, sent.id, run).code(BAD_GATEWAY, "HELD_INTENT_CONSULTATION_FAILED")
        support.close(manager, sent.id, run).code(BAD_GATEWAY, "HELD_INTENT_CONSULTATION_FAILED")

        assertSoftly {
            authorizations.statusOf(sent.id) shouldBe "PENDING"
            support.heldReason(sent.id) shouldBe "UNKNOWN_STATE"
            support.resolutions(sent.id) shouldBe 0
        }
    }

    @Test
    fun `a reply with a card-like id is refused without echoing it`(output: CapturedOutput) {
        val manager = held.manager()
        val sent = authorizations.sent()
        support.hold(sent.id, "UNKNOWN_STATE")
        authorizations.stubOrder(
            sent.orderId,
            authorizedOrder(
                sent.reference,
                sent.orderId,
                payment = authorizedPayment(TerminalCheckTestSupport.TEST_PAN),
            ),
        )
        val run = support.run(support.authorizationOf(sent.id))

        val confirmation = support.confirm(manager, sent.id, run)
        val closure = support.close(manager, sent.id, run)

        confirmation.code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        closure.code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")
        assertSoftly {
            support.heldReason(sent.id) shouldBe "UNKNOWN_STATE"
            support.resolutions(sent.id) shouldBe 0
            confirmation.getContentAsString(Charsets.UTF_8) shouldNotContain TerminalCheckTestSupport.TEST_PAN
            closure.getContentAsString(Charsets.UTF_8) shouldNotContain TerminalCheckTestSupport.TEST_PAN
            output.all shouldNotContain TerminalCheckTestSupport.TEST_PAN
        }
    }

    @Test
    fun `the confirmation asks approval before the consultation and a refusal keeps the token`() {
        val finance = held.finance()
        val sent = authorizations.sent()
        support.hold(sent.id, "UNKNOWN_STATE")
        authorizations.stubOrder(
            sent.orderId,
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(newPaymentId())),
        )
        val auth = support.authorizationOf(sent.id)
        val run = support.run(auth)
        FakePspTestServer.server.resetRequests()

        val required = support.confirm(finance, sent.id, run)
        required.code(FORBIDDEN, "APPROVAL_REQUIRED")
        FakePspTestServer.server.allServeEvents.shouldBeEmpty()

        val approver = held.approver()
        val token = held.approval(finance, required.body(), approver)
        // A recusa pela order consultada (depois da prova, antes da escrita) não gasta o token.
        authorizations.stubOrder(sent.orderId, order(sent.reference, status = "canceled", id = sent.orderId))
        support.confirm(finance, sent.id, run, token = token).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        authorizations.stubOrder(
            sent.orderId,
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(newPaymentId())),
        )
        val response = support.confirm(finance, sent.id, run, token = token)

        response.ok()
        assertSoftly {
            response.body()["approvedBy"].asString() shouldBe
                approver.first.id.value
                    .toString()
            authorizations.statusOf(sent.id) shouldBe "AUTHORIZED"
            support.resolutions(sent.id) shouldBe 1
        }
    }

    private companion object {
        const val OK = 200
        const val FORBIDDEN = 403
        const val UNPROCESSABLE = 422
        const val SERVER_ERROR = 500
        const val BAD_GATEWAY = 502
    }
}
