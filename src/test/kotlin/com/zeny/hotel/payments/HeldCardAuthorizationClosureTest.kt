package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

/**
 * O encerramento da pré-autorização Smart POS segura (E30 do M7): com a prova da conciliação (execução da porta que
 * cobre a vida dela, sem transação da nossa referência) e a consulta nova que mostra a order final sem pagamento, a
 * `PENDING` vira `DECLINED`, a `AUTHORIZED` vira `RELEASED` (a captura pendente falha) e a `EXPIRED` só deixa de ser
 * segura; em todos, a marca sai e a resolução fica gravada. Sem a prova, nada muda.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldCardAuthorizationClosureTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val properties: PaymentsProperties,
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

    /** Uma pré-autorização pendente com a order enviada, segura pelo [reason]. */
    private fun heldPending(reason: String = "MISMATCH"): TerminalAuthorizationTestSupport.Sent {
        val sent = authorizations.sent()
        support.hold(sent.id, reason)
        return sent
    }

    private fun canceled(sent: TerminalAuthorizationTestSupport.Sent) =
        authorizations.stubOrder(sent.orderId, order(sent.reference, status = "canceled", id = sent.orderId))

    private fun consultations(): Int =
        FakePspTestServer.server.findAll(getRequestedFor(urlPathMatching("$ORDERS.*"))).size

    @Test
    fun `lists the held pre-authorization`() {
        val sent = heldPending("UNKNOWN_STATE")
        val other = authorizations.sent()

        val response = held.get(held.manager(), "${HeldCardAuthorizationTestSupport.PATH}?limit=100")

        response.ok()
        val items = response.body()["items"].values().associateBy { it["authorizationId"].asString() }
        assertSoftly {
            items[sent.id.value.toString()]?.get("holdReason")?.asString() shouldBe "UNKNOWN_STATE"
            items[sent.id.value.toString()]?.get("status")?.asString() shouldBe "PENDING"
            items[sent.id.value.toString()]?.get("provider")?.asString() shouldBe "FAKE_PSP"
            items[sent.id.value.toString()]?.get("captureInProgress")?.asBoolean() shouldBe false
            items[sent.id.value.toString()]?.get("releaseRequested")?.asBoolean() shouldBe false
            items.containsKey(other.id.value.toString()) shouldBe false
            response.getContentAsString(Charsets.UTF_8) shouldNotContain sent.reference
            response.getContentAsString(Charsets.UTF_8) shouldNotContain sent.orderId
        }
    }

    @Test
    fun `closes the pending one as declined when the order was canceled`() {
        val sent = heldPending()
        canceled(sent)
        val run = support.run(support.authorizationOf(sent.id))

        val response = support.close(held.manager(), sent.id, run)

        response.ok()
        assertSoftly {
            response.body()["action"].asString() shouldBe "CLOSED"
            response.body()["status"].asString() shouldBe "DECLINED"
            response.body()["holdReason"].asString() shouldBe "MISMATCH"
            authorizations.statusOf(sent.id) shouldBe "DECLINED"
            support.heldReason(sent.id) shouldBe null
            support.resolutions(sent.id) shouldBe 1
            held.fixtures.trail("payments.held-card-authorization.close").isNotEmpty() shouldBe true
        }
    }

    @Test
    fun `closes the unrecorded one as expired when no order is found`() {
        val id = authorizations.start()
        support.hold(id, "ORDER_NOT_RECORDED")
        TerminalOperationTestSupport.stubSearch(authorizations.reference(id))
        val run = support.run(support.authorizationOf(id))

        val response = support.close(held.manager(), id, run)

        response.ok()
        assertSoftly {
            response.body()["status"].asString() shouldBe "EXPIRED"
            authorizations.statusOf(id) shouldBe "EXPIRED"
            support.heldReason(id) shouldBe null
        }
    }

    @Test
    fun `closes the authorized one as released and fails the pending capture`() {
        val authorized = captures.authorized()
        val capture = captures.capture(authorized)
        support.hold(authorized.id, "UNKNOWN_STATE")
        authorizations.stubOrder(
            authorized.orderId,
            order(authorized.reference, status = "canceled", id = authorized.orderId, amount = authorized.total()),
        )
        val run = support.run(support.authorizationOf(authorized.id))

        val response = support.close(held.manager(), authorized.id, run)

        response.ok()
        assertSoftly {
            response.body()["status"].asString() shouldBe "RELEASED"
            authorizations.statusOf(authorized.id) shouldBe "RELEASED"
            support.intentStatus(capture.intentId) shouldBe ("FAILED" to "HELD_CARD_AUTHORIZATION_RESOLVED")
            held.failedEvents(capture.intentId.value) shouldBe 1
            support.heldReason(authorized.id) shouldBe null
        }
    }

    @Test
    fun `closes the expired one without changing its status`() {
        val sent = authorizations.sent()
        clock.ahead(properties.smartPos.intentValidity + properties.smartPos.expiryGrace + Duration.ofMinutes(1)) {
            authorizations.stubOrder(sent.orderId, order(sent.reference, id = sent.orderId))
            authorizations.stubCancel(sent.orderId, CONFLICT)
            checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        }
        support.hold(sent.id, "UNKNOWN_STATE")
        canceled(sent)
        val run = support.run(support.authorizationOf(sent.id))

        val response = support.close(held.manager(), sent.id, run)

        response.ok()
        assertSoftly {
            response.body()["status"].asString() shouldBe "EXPIRED"
            authorizations.statusOf(sent.id) shouldBe "EXPIRED"
            support.heldReason(sent.id) shouldBe null
        }
    }

    @Test
    fun `refuses without proof and changes nothing`() {
        val manager = held.manager()
        val cases =
            mapOf<String, (TerminalAuthorizationTestSupport.Sent) -> MockHttpServletResponse>(
                "order ainda autorizada" to { sent ->
                    authorizations.stubOrder(
                        sent.orderId,
                        TerminalAuthorizationTestSupport.authorizedOrder(sent.reference, sent.orderId),
                    )
                    support.close(manager, sent.id, support.run(support.authorizationOf(sent.id)))
                },
                "transação da nossa referência" to { sent ->
                    canceled(sent)
                    val auth = support.authorizationOf(sent.id)
                    support.close(manager, sent.id, support.run(auth, listOf(support.cardItem(auth, newPaymentId()))))
                },
                "execução que não cobre" to { sent ->
                    canceled(sent)
                    support.close(manager, sent.id, support.run(support.authorizationOf(sent.id), covering = false))
                },
                "extrato" to { sent ->
                    canceled(sent)
                    val run =
                        support.run(support.authorizationOf(sent.id), source = ReconciliationSource.STATEMENT)
                    support.close(manager, sent.id, run)
                },
            )
        val expected =
            mapOf(
                "order ainda autorizada" to "HELD_INTENT_ORDER_NOT_FINAL",
                "transação da nossa referência" to "HELD_INTENT_PROOF_MISMATCH",
                "execução que não cobre" to "HELD_INTENT_PROOF_MISMATCH",
                "extrato" to "HELD_INTENT_PROOF_MISMATCH",
            )
        cases.forEach { (name, call) ->
            withClue(name) {
                val sent = heldPending()
                call(sent).code(UNPROCESSABLE, expected.getValue(name))
                assertSoftly {
                    authorizations.statusOf(sent.id) shouldBe "PENDING"
                    support.heldReason(sent.id) shouldBe "MISMATCH"
                    support.resolutions(sent.id) shouldBe 0
                }
            }
        }
    }

    @Test
    fun `refuses what is not held, unknown and the unknown run`() {
        val manager = held.manager()
        val notHeld = authorizations.sent()
        val sent = heldPending()

        support
            .close(manager, notHeld.id, support.run(support.authorizationOf(notHeld.id)))
            .code(UNPROCESSABLE, "CARD_AUTHORIZATION_NOT_HELD")
        support
            .close(manager, CardAuthorizationId(UuidV7.generate()), UuidV7.generate())
            .code(NOT_FOUND, "CARD_AUTHORIZATION_NOT_FOUND")
        support
            .close(manager, sent.id, UuidV7.generate())
            .code(BAD_REQUEST, "HELD_INTENT_UNKNOWN_RECONCILIATION_RUN")
        support.resolutions(sent.id) shouldBe 0
    }

    @Test
    fun `asks for approval before consulting the acquirer`() {
        val finance = held.finance()
        val sent = heldPending()
        canceled(sent)
        val run = support.run(support.authorizationOf(sent.id))
        val before = consultations()

        val refused = support.close(finance, sent.id, run)

        refused.code(FORBIDDEN, "APPROVAL_REQUIRED")
        consultations() shouldBe before
        support.close(held.resolverOnly(), sent.id, run).code(FORBIDDEN, "PERMISSION_DENIED")
        val token = held.approval(finance, refused.body(), held.approver())
        val approved = support.close(finance, sent.id, run, token = token)
        approved.ok()
        assertSoftly {
            approved.body()["approvedBy"].isNull shouldBe false
            authorizations.statusOf(sent.id) shouldBe "DECLINED"
        }
    }

    private fun CardCaptureSmartPosTestSupport.Authorized.total() = CardCaptureSmartPosTestSupport.TOTAL

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
    }
}
