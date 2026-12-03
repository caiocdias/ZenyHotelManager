package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newOrderId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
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
import java.util.UUID

/**
 * Ataque do testador à consulta Smart POS da resolução (E29 do M7, D10): a resposta do adquirente que não casa com a
 * operação gravada (outra order, outro terminal, pagamento de outro valor) não confirma, e a busca pela referência
 * com uma order final e outra aprovada, ou a order devolvida, não encerra.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do apoio
class HeldIntentSmartPosAttackTest(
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

    private fun MockHttpServletResponse.code(
        status: Int,
        code: String,
    ) {
        withClue(getContentAsString(Charsets.UTF_8)) {
            this.status shouldBe status
            val body: JsonNode = jsonMapper.readTree(getContentAsString(Charsets.UTF_8))
            body["code"].asString() shouldBe code
        }
    }

    private fun heldSent(
        reason: HeldReason = HeldReason.UNKNOWN_STATE,
    ): Pair<TerminalCheckTestSupport.Sent, HeldIntentTestSupport.Intent> {
        val sent = terminal.sent(expiresIn = Duration.ofMinutes(EXPIRES_MINUTES))
        return sent to support.holdTerminal(sent.intentId.value, reason)
    }

    private fun untouched(intent: UUID) =
        assertSoftly {
            support.status(intent) shouldBe "PENDING"
            support.resolutions(intent) shouldBe 0
            support.succeededEvents(intent) shouldBe 0
            support.failedEvents(intent) shouldBe 0
            terminal.cardTransactions(PaymentIntentId(intent)).shouldBeEmpty()
        }

    @Test
    fun `the consulted order that is not the recorded one does not prove the confirmation`() {
        val manager = support.manager()
        val (sent, intent) = heldSent()
        val paymentId = newPaymentId()
        // O adquirente responde à consulta da order gravada com outra order, aprovada e da nossa referência.
        terminal.stubOrder(sent.orderId, order(newOrderId(), sent.reference, "processed", payment(paymentId)))
        val item = support.cardItem(intent, paymentId)
        support.run(intent, listOf(item))

        support.confirm(manager, intent.id, item.id).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        untouched(intent.id)
    }

    @Test
    fun `an approved order on another terminal does not prove the confirmation`() {
        val manager = support.manager()
        val (sent, intent) = heldSent()
        val paymentId = newPaymentId()
        terminal.stubOrder(
            sent.orderId,
            order(
                sent.orderId,
                sent.reference,
                "processed",
                payment(paymentId),
                terminal = TerminalOperationTestSupport.SECOND_TERMINAL,
            ),
        )
        val item = support.cardItem(intent, paymentId)
        support.run(intent, listOf(item))

        support.confirm(manager, intent.id, item.id).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        untouched(intent.id)
    }

    @Test
    fun `an approved order whose payment has another amount does not prove the confirmation`() {
        val manager = support.manager()
        val (sent, intent) = heldSent()
        val paymentId = newPaymentId()
        terminal.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(paymentId, amount = OTHER_AMOUNT)),
        )
        val item = support.cardItem(intent, paymentId)
        support.run(intent, listOf(item))

        support.confirm(manager, intent.id, item.id).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        untouched(intent.id)
    }

    @Test
    fun `a search with a canceled order and an approved one does not close the unrecorded intent`() {
        val manager = support.manager()
        val started = terminal.started(expiresIn = Duration.ofMinutes(EXPIRES_MINUTES))
        val intent = support.holdTerminal(started.intentId.value, HeldReason.ORDER_NOT_RECORDED)
        val reference = terminal.reference(started.intentId)
        TerminalOperationTestSupport.stubSearch(
            reference,
            order(newOrderId(), reference, "canceled"),
            order(newOrderId(), reference, "processed", payment()),
        )

        support
            .close(manager, intent.id, support.run(intent))
            .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        untouched(intent.id)
    }

    @Test
    fun `a refunded order does not close the intent`() {
        val manager = support.manager()
        val (sent, intent) = heldSent(HeldReason.MISMATCH)
        terminal.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "refunded", payment(status = "refunded")),
        )

        support
            .close(manager, intent.id, support.run(intent))
            .code(UNPROCESSABLE, "HELD_INTENT_ORDER_NOT_FINAL")

        untouched(intent.id)
    }

    private companion object {
        const val UNPROCESSABLE = 422
        const val EXPIRES_MINUTES = 30L
        const val OTHER_AMOUNT = "1.00"
    }
}
