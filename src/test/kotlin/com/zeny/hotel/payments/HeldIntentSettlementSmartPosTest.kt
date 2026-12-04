package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.shared.DomainException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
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
 * A venda Smart POS segura já final (E40 do M7): o desfecho vem da consulta nova ao adquirente. A confirmada com a
 * order aprovada pelo nosso pagamento é `CLEARED` e volta a ter estorno integrado; a reembolsada fora do servidor é
 * `RETURNED_OUTSIDE` e o estorno integrado segue recusado (o reembolso manual da conta a registra); a vencida com a
 * order cancelada é `CLEARED`, com o aprovado tardio devolvido no terminal é `RETURNED_OUTSIDE`, e com o aprovado não
 * devolvido é recusada; a consulta que falha não grava nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por caso
class HeldIntentSettlementSmartPosTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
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
) : FakePspIntegrationTest() {
    private val refunds = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val terminals = refunds.terminals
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

    private fun MockHttpServletResponse.outcome(): String {
        withClue(getContentAsString(Charsets.UTF_8)) { status shouldBe OK }
        return body()["outcome"].asString()
    }

    /** Uma venda Smart POS confirmada e depois segura (a verificação não entendeu a order). */
    private fun heldSale(): TerminalRefundTestSupport.Sale {
        val sale = refunds.confirmedSale()
        support.holdTerminal(sale.intentId.value, HeldReason.UNKNOWN_STATE)
        return sale
    }

    /** Uma intenção Smart POS vencida pela prova da order pendente e depois segura. */
    private fun heldExpired(): TerminalCheckTestSupport.Sent {
        val sent = terminals.sent(expiresIn = Duration.ofMinutes(1))
        terminals.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
        terminals.parkOthers(sent.intentId)
        clock.ahead(Duration.ofMinutes(EXPIRY_MINUTES)) {
            checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        }
        support.holdTerminal(sent.intentId.value, HeldReason.UNKNOWN_STATE)
        return sent
    }

    private fun held(intent: PaymentIntentId): Boolean = checkNotNull(payments.terminalOperation(intent)).held

    @Test
    fun `lists the held confirmed sale with its status`() {
        val sale = heldSale()
        val pending = terminals.sent()
        support.holdTerminal(pending.intentId.value, HeldReason.UNKNOWN_STATE)

        val response = support.get(support.manager(), "${HeldIntentTestSupport.FINAL_PATH}?limit=100")

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        val items = response.body()["items"].values().associateBy { it["intentId"].asString() }
        assertSoftly {
            items.keys shouldContain sale.intentId.value.toString()
            items.keys shouldNotContain pending.intentId.value.toString()
            val shown = items.getValue(sale.intentId.value.toString())
            shown["method"].asString() shouldBe "SMART_POS"
            shown["holdReason"].asString() shouldBe "UNKNOWN_STATE"
            shown["status"].asString() shouldBe "SUCCEEDED"
        }
    }

    @Test
    fun `a held sale refunded outside the server is returned outside and keeps the integrated refund refused`() {
        val sale = heldSale()
        refunds.stubOrder(sale, refunds.refundedOrder(sale))
        payments.refundSupport(sale.intentId) shouldBe RefundSupport.NOT_SUPPORTED

        val response = support.settle(support.manager(), sale.intentId.value)

        assertSoftly {
            response.outcome() shouldBe "RETURNED_OUTSIDE"
            response.body()["status"].asString() shouldBe "SUCCEEDED"
            support.status(sale.intentId.value) shouldBe "SUCCEEDED"
            held(sale.intentId) shouldBe false
            payments.refundSupport(sale.intentId) shouldBe RefundSupport.NOT_SUPPORTED
            terminals.cardTransactions(sale.intentId).size shouldBe 1
            support.settlements(sale.intentId.value) shouldBe 1L
            support.fixtures.trail("payments.held-intent.settle", null).any {
                it.after?.contains(sale.intentId.value.toString()) == true
            } shouldBe true
        }
        val refused =
            shouldThrow<DomainException> {
                payments.requestRefund(sale.intentId, Money.of(TerminalOperationTestSupport.AMOUNT))
            }
        refused.code.value shouldBe "PAYMENT_REFUND_NOT_SUPPORTED"
    }

    @Test
    fun `a held sale whose order still shows our approved payment is cleared and refundable again`() {
        val sale = heldSale()
        refunds.stubOrder(sale, refunds.order(sale, "processed"))

        support.settle(support.manager(), sale.intentId.value).outcome() shouldBe "CLEARED"

        assertSoftly {
            held(sale.intentId) shouldBe false
            payments.refundSupport(sale.intentId) shouldBe RefundSupport.SUPPORTED
            support.status(sale.intentId.value) shouldBe "SUCCEEDED"
        }
    }

    @Test
    fun `a held sale is refused when the order shows another payment or is still open`() {
        val manager = support.manager()
        val other = heldSale()
        refunds.stubOrder(other, refunds.order(other.sent, "processed", TerminalCheckTestSupport.newPaymentId()))
        val open = heldSale()
        terminals.stubOrder(open.orderId, order(open.orderId, open.sent.reference, "at_terminal"))

        support.settle(manager, other.intentId.value).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        support.settle(manager, open.intentId.value).code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        assertSoftly {
            support.settlements(other.intentId.value) shouldBe 0L
            support.settlements(open.intentId.value) shouldBe 0L
            held(other.intentId) shouldBe true
            held(open.intentId) shouldBe true
        }
    }

    @Test
    fun `a held expired intent is cleared by a canceled order and returned outside by a refunded late approval`() {
        val manager = support.manager()
        val canceled = heldExpired()
        terminals.stubOrder(canceled.orderId, order(canceled.orderId, canceled.reference, "canceled"))
        val refunded = heldExpired()
        terminals.stubOrder(
            refunded.orderId,
            refunds.order(
                refunded,
                "refunded",
                TerminalCheckTestSupport.newPaymentId(),
                refund(status = "processed"),
                paymentStatus = "refunded",
            ),
        )
        val approved = heldExpired()
        terminals.stubOrder(
            approved.orderId,
            refunds.order(approved, "processed", TerminalCheckTestSupport.newPaymentId()),
        )

        assertSoftly {
            support.settle(manager, canceled.intentId.value).outcome() shouldBe "CLEARED"
            support.settle(manager, refunded.intentId.value).outcome() shouldBe "RETURNED_OUTSIDE"
            support
                .settle(manager, approved.intentId.value)
                .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")
            support.status(canceled.intentId.value) shouldBe "EXPIRED"
            support.status(refunded.intentId.value) shouldBe "EXPIRED"
            held(canceled.intentId) shouldBe false
            held(approved.intentId) shouldBe true
            support.settlements(approved.intentId.value) shouldBe 0L
        }
    }

    @Test
    fun `a sale closed by E29 with unowned money is returned outside without consulting the order`() {
        val manager = support.manager()
        val sent = terminals.sent()
        val intent = support.holdTerminal(sent.intentId.value, HeldReason.MISMATCH)
        terminals.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "canceled"))
        val money = support.cardItem(intent, TerminalCheckTestSupport.newPaymentId(), amount = "51.00")
        support.close(manager, intent.id, support.run(intent, listOf(money))).status shouldBe OK
        val before = terminals.queries(sent.orderId)

        support.settle(manager, intent.id).outcome() shouldBe "RETURNED_OUTSIDE"

        assertSoftly {
            terminals.queries(sent.orderId) shouldBe before
            support.status(intent.id) shouldBe "FAILED"
            held(sent.intentId) shouldBe false
            jdbc
                .sql("SELECT reconciliation_item_id FROM payments.held_intent_settlement WHERE intent_id = :id")
                .param("id", intent.id)
                .query(java.util.UUID::class.java)
                .single() shouldBe money.id
        }
    }

    @Test
    fun `a refund still processing at the acquirer asks to wait`() {
        val sale = heldSale()
        refunds.stubOrder(sale, refunds.order(sale, "processed", refund(status = "in_process")))

        support.settle(support.manager(), sale.intentId.value).code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        support.settlements(sale.intentId.value) shouldBe 0L
    }

    @Test
    fun `an expired intent never recorded is cleared when every order found is final without payment`() {
        val started = terminals.started(expiresIn = Duration.ofMinutes(1))
        terminals.parkOthers(started.intentId)
        clock.ahead(Duration.ofMinutes(EXPIRY_MINUTES)) {
            checks.check(started.intentId) shouldBe TerminalCheckOutcome.Expired
        }
        support.holdTerminal(started.intentId.value, HeldReason.ORDER_NOT_RECORDED)
        val reference = terminals.reference(started.intentId)
        TerminalOperationTestSupport.stubSearch(
            reference,
            order(TerminalCheckTestSupport.newOrderId(), reference, "canceled"),
            order(TerminalCheckTestSupport.newOrderId(), reference, "failed"),
        )

        support.settle(support.manager(), started.intentId.value).outcome() shouldBe "CLEARED"

        held(started.intentId) shouldBe false
    }

    @Test
    fun `a failed consultation writes nothing and the approval is asked before any call`() {
        val sale = heldSale()
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${sale.orderId}")).willReturn(aResponse().withStatus(SERVER_ERROR)),
        )

        val before = terminals.queries(sale.orderId)

        support.settle(support.finance(), sale.intentId.value).code(FORBIDDEN, "APPROVAL_REQUIRED")
        terminals.queries(sale.orderId) shouldBe before
        support
            .settle(support.manager(), sale.intentId.value)
            .code(BAD_GATEWAY, "HELD_INTENT_CONSULTATION_FAILED")

        assertSoftly {
            support.settlements(sale.intentId.value) shouldBe 0L
            held(sale.intentId) shouldBe true
        }
    }

    private companion object {
        const val OK = 200
        const val FORBIDDEN = 403
        const val UNPROCESSABLE = 422
        const val SERVER_ERROR = 500
        const val BAD_GATEWAY = 502
        const val EXPIRY_MINUTES = 4L
    }
}
