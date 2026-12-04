package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import java.util.UUID

/**
 * A intenção Smart POS `PENDING` segura por `MISMATCH` cuja order tem pagamento aprovado de outro valor (E41 do M7):
 * o encerramento da E29 aceita a order reembolsada por inteiro (a consulta nova ao adquirente), grava na mesma
 * transação o caminho do dinheiro da E40 (`RETURNED_OUTSIDE`) e tira o `held`; o pagamento de outro valor ainda não
 * devolvido, o reembolso parcial ou em processamento e a order que não é nossa não encerram nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do apoio
class HeldIntentMismatchRefundedTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired checks: TerminalOperationChecks,
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
) : FakePspIntegrationTest() {
    private val sales = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val terminal = sales.terminals
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)
    private val iamSupport = iam

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iamSupport.enableFakePsp()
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

    /** A intenção Smart POS com a order enviada, segura pelo [reason]. */
    private fun held(
        reason: HeldReason = HeldReason.MISMATCH,
    ): Pair<TerminalCheckTestSupport.Sent, HeldIntentTestSupport.Intent> {
        val sent = terminal.sent(expiresIn = Duration.ofMinutes(EXPIRES_MINUTES))
        return sent to support.holdTerminal(sent.intentId.value, reason)
    }

    /** A order da intenção com o pagamento [paymentId] de [OTHER] e os [refunds] (JSON cru). */
    @Suppress("LongParameterList") // um campo da order por parâmetro
    private fun otherValueOrder(
        sent: TerminalCheckTestSupport.Sent,
        status: String,
        paymentId: String,
        vararg refunds: String,
        paymentStatus: String = "refunded",
        terminalRef: String = TerminalOperationTestSupport.TERMINAL,
    ): String =
        """{"id":"${sent.orderId}","type":"point","status":"$status","external_reference":"${sent.reference}",""" +
            """"total_amount":"$OTHER","config":{"point":{"terminal_id":"$terminalRef"}},""" +
            """"transactions":{"payments":[${payment(paymentId, paymentStatus, OTHER)}],""" +
            """"refunds":[${refunds.joinToString(",")}]}}"""

    private fun fullRefund() = refund(status = "processed", amount = OTHER)

    private fun unresolved(intent: UUID) =
        assertSoftly {
            support.status(intent) shouldBe "PENDING"
            support.resolutions(intent) shouldBe 0
            support.settlements(intent) shouldBe 0L
            support.failedEvents(intent) shouldBe 0
            terminal.cardTransactions(PaymentIntentId(intent)).shouldBeEmpty()
        }

    private fun listed(
        caller: HeldIntentTestSupport.Caller,
        path: String,
    ): List<String> {
        val response = support.get(caller, "$path?limit=100")
        response.status shouldBe OK
        return response.body()["items"].values().map { it["intentId"].asString() }
    }

    private fun settlementColumn(
        intent: UUID,
        column: String,
    ): String? =
        jdbc
            .sql("SELECT $column::text FROM payments.held_intent_settlement WHERE intent_id = :id")
            .param("id", intent)
            .query(String::class.java)
            .optional()
            .orElse(null)

    @Test
    fun `a mismatch whose other-value payment was fully refunded at the terminal is closed and returned outside`() {
        val manager = support.manager()
        val (sent, intent) = held()
        val paymentId = newPaymentId()
        terminal.stubOrder(sent.orderId, otherValueOrder(sent, "refunded", paymentId, fullRefund()))
        val money = support.cardItem(intent, paymentId, amount = OTHER)
        val run = support.run(intent, listOf(money))
        listed(manager, PATH) shouldContainId intent.id

        val response = support.close(manager, intent.id, run, reason = "Estornado no terminal, valor digitado errado")

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            response.body()["action"].asString() shouldBe "CLOSED"
            support.status(intent.id) shouldBe "FAILED"
            support.failedEvents(intent.id) shouldBe 1
            support.resolutions(intent.id) shouldBe 1
            support.settlements(intent.id) shouldBe 1L
            settlementColumn(intent.id, "outcome") shouldBe "RETURNED_OUTSIDE"
            settlementColumn(intent.id, "intent_status") shouldBe "FAILED"
            settlementColumn(intent.id, "hold_reason") shouldBe "MISMATCH"
            settlementColumn(intent.id, "reconciliation_item_id") shouldBe money.id.toString()
            settlementColumn(intent.id, "approved_by") shouldBe null
            checkNotNull(payments.terminalOperation(sent.intentId)).held shouldBe false
            listed(manager, PATH) shouldNotContain intent.id.toString()
            listed(manager, FINAL_PATH) shouldNotContain intent.id.toString()
            terminal.cardTransactions(sent.intentId).shouldBeEmpty()
            val trail = support.fixtures.trail("payments.held-intent.close")
            val after = trail.mapNotNull { it.after }.filter { it.contains(intent.id.toString()) }
            after.any { it.contains("RETURNED_OUTSIDE") } shouldBe true
            after.joinToString() shouldNotContain paymentId
            after.joinToString() shouldContain "Estornado no terminal"
        }
        // Repetir: já resolvida, e a resolução da E40 não aceita outra.
        support.close(manager, intent.id, run).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")
        support.settle(manager, intent.id).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")
    }

    @Test
    fun `the refunded closure without the money item in the run still records the money returned outside`() {
        val (sent, intent) = held()
        terminal.stubOrder(sent.orderId, otherValueOrder(sent, "refunded", newPaymentId(), fullRefund()))

        val response = support.close(support.manager(), intent.id, support.run(intent))

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            support.status(intent.id) shouldBe "FAILED"
            settlementColumn(intent.id, "outcome") shouldBe "RETURNED_OUTSIDE"
            settlementColumn(intent.id, "reconciliation_item_id") shouldBe null
            checkNotNull(payments.terminalOperation(sent.intentId)).held shouldBe false
        }
    }

    @Test
    fun `an approval token is recorded in both rows`() {
        val finance = support.finance()
        val (sent, intent) = held()
        terminal.stubOrder(sent.orderId, otherValueOrder(sent, "refunded", newPaymentId(), fullRefund()))
        val run = support.run(intent)
        val required = support.close(finance, intent.id, run).body()
        val approver = support.approver()
        val token = support.approval(finance, required, approver)

        val response = support.close(finance, intent.id, run, token = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        val approverId =
            approver.first.id.value
                .toString()
        assertSoftly {
            response.body()["approvedBy"].asString() shouldBe approverId
            settlementColumn(intent.id, "approved_by") shouldBe approverId
        }
    }

    @Test
    fun `nothing is closed while the other-value money is not wholly returned or the order is not ours`() {
        val manager = support.manager()
        val cases =
            mapOf(
                "aprovada de outro valor, sem estorno" to
                    Triple(HeldReason.MISMATCH, "ORDER_NOT_FINAL") { s: Sent ->
                        otherValueOrder(s, "processed", newPaymentId(), paymentStatus = "processed")
                    },
                "reembolso parcial" to
                    Triple(HeldReason.MISMATCH, "ORDER_NOT_FINAL") { s: Sent ->
                        otherValueOrder(
                            s,
                            "processed",
                            newPaymentId(),
                            refund(status = "processed", amount = "20.00"),
                            paymentStatus = "processed",
                        )
                    },
                "reembolso em processamento" to
                    Triple(HeldReason.MISMATCH, "ORDER_NOT_FINAL") { s: Sent ->
                        otherValueOrder(
                            s,
                            "processed",
                            newPaymentId(),
                            refund(status = "in_process", amount = OTHER),
                            paymentStatus = "processed",
                        )
                    },
                "outro terminal" to
                    Triple(HeldReason.MISMATCH, "ORDER_NOT_FINAL") { s: Sent ->
                        otherValueOrder(
                            s,
                            "refunded",
                            newPaymentId(),
                            fullRefund(),
                            terminalRef = TerminalOperationTestSupport.SECOND_TERMINAL,
                        )
                    },
                "segura por UNKNOWN_STATE" to
                    Triple(HeldReason.UNKNOWN_STATE, "ORDER_NOT_FINAL") { s: Sent ->
                        otherValueOrder(s, "refunded", newPaymentId(), fullRefund())
                    },
            )
        cases.forEach { (name, case) ->
            withClue(name) {
                val (sent, intent) = held(case.first)
                terminal.stubOrder(sent.orderId, case.third(sent))

                support.close(manager, intent.id, support.run(intent)).code(UNPROCESSABLE, "HELD_INTENT_${case.second}")

                unresolved(intent.id)
                checkNotNull(payments.terminalOperation(sent.intentId)).held shouldBe true
            }
        }
    }

    @Test
    fun `a refunded payment already recorded on another sale does not close`() {
        val usedPaymentId = sales.confirmedSale().paymentId
        val (sent, intent) = held()
        terminal.stubOrder(sent.orderId, otherValueOrder(sent, "refunded", usedPaymentId, fullRefund()))

        support
            .close(support.manager(), intent.id, support.run(intent))
            .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        unresolved(intent.id)
    }

    @Test
    fun `the refunded closure still needs the run that covers the intent`() {
        val (sent, intent) = held()
        terminal.stubOrder(sent.orderId, otherValueOrder(sent, "refunded", newPaymentId(), fullRefund()))

        support
            .close(support.manager(), intent.id, support.run(intent, covering = false))
            .code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        unresolved(intent.id)
    }

    private infix fun List<String>.shouldContainId(id: UUID) =
        withClue("lista") { contains(id.toString()) shouldBe true }

    private companion object {
        const val OK = 200
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val EXPIRES_MINUTES = 30L
        const val OTHER = "51.00"
        const val PATH = "/api/v1/payments/held-intents"
        const val FINAL_PATH = "/api/v1/payments/final-held-intents"
    }
}

private typealias Sent = TerminalCheckTestSupport.Sent
