package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.HeldIntentEvents
import com.zeny.hotel.payments.HeldIntentTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID

/**
 * O pedido de recebimento Smart POS com a intenção segura e a resolução dela (E29 do M7, D3 e D10): segura, o pedido
 * mostra `card.held` e segura o acerto; confirmada pela consulta ao adquirente, o recebimento entra no turno e `held`
 * cai; encerrada com a order cancelada, `held` cai, a cobrança fica `FAILED` e o acerto é liberado.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, HeldIntentEvents::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class HeldSmartPosReceiptTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val billingApi: BillingApi,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
) : FakePspIntegrationTest() {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val held =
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

    @Test
    fun `a confirmed held intent is recorded in the shift and stops holding the settlement`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier, smartPos.body() + ("deposit" to true))
            val intent = held.holdTerminal(requested.intentId.value, HeldReason.UNKNOWN_STATE)
            val paymentId =
                com.zeny.hotel.payments.TerminalCheckTestSupport
                    .newPaymentId()
            smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment(paymentId)))
            card(folio, requested.id, cashier)["held"].asBoolean() shouldBe true
            shouldThrow<DepositSettlementInProgressException> { settle(folio) }
            val item = held.cardItem(intent, paymentId)
            held.run(intent, listOf(item))

            val response = held.confirm(held.manager(), intent.id, item.id)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            awaitReceipt(requested.id)
            val payment = paymentsOf(folio).single()
            assertSoftly {
                receipt(requested.id).status shouldBe "RECORDED"
                payment.shiftId shouldBe shift
                payment.intentId shouldBe intent.id
                card(folio, requested.id, cashier)["chargeStatus"].asString() shouldBe "SUCCEEDED"
                card(folio, requested.id, cashier)["held"].asBoolean() shouldBe false
                settle(folio).folioId.value shouldBe folio
            }
        }

    @Test
    fun `a confirmed held intent without an open shift waits to be allocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            with(
                billing,
            ) { call(org.springframework.http.HttpMethod.POST, "/api/v1/folios/$folio/close", admin).expect(OK) }
            val intent = held.holdTerminal(requested.intentId.value, HeldReason.UNKNOWN_STATE)
            val paymentId =
                com.zeny.hotel.payments.TerminalCheckTestSupport
                    .newPaymentId()
            smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment(paymentId)))
            val item = held.cardItem(intent, paymentId)
            held.run(intent, listOf(item))

            val response = held.confirm(held.manager(), intent.id, item.id)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            awaitReceipt(requested.id)
            assertSoftly {
                receipt(requested.id).status shouldBe "UNALLOCATED"
                paymentsOf(folio).size shouldBe 0
                card(folio, requested.id, cashier)["held"].asBoolean() shouldBe false
            }
        }

    @Test
    fun `a closed held intent stops holding and frees the settlement`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier, smartPos.body() + ("deposit" to true))
            val intent = held.holdTerminal(requested.intentId.value, HeldReason.UNKNOWN_STATE)
            smartPos.stubOrder(requested, smartPos.order(requested, "canceled"))
            card(folio, requested.id, cashier).let {
                it["chargeStatus"].asString() shouldBe "PENDING"
                it["held"].asBoolean() shouldBe true
            }
            shouldThrow<DepositSettlementInProgressException> { settle(folio) }

            val response = held.close(held.manager(), intent.id, held.run(intent))

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            assertSoftly {
                card(folio, requested.id, cashier)["chargeStatus"].asString() shouldBe "FAILED"
                card(folio, requested.id, cashier)["held"].asBoolean() shouldBe false
                settle(folio).folioId.value shouldBe folio
            }
        }

    private fun card(
        folio: UUID,
        request: UUID,
        cashier: ReceiptRequestFixtures.Operator,
    ) = with(receipts.billing) {
        call(GET, "/api/v1/folios/$folio/receipt-requests/$request", cashier.auth).expect(OK)["card"]
    }

    /** Espera o `billing` reagir ao `PaymentSucceeded` (o pedido deixa de aguardar o pagamento). */
    private fun awaitReceipt(request: UUID) {
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until {
            receipts.receipt(request).status != "AWAITING_PAYMENT"
        }
    }

    private fun settle(folio: UUID) =
        checkNotNull(transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) })

    private companion object {
        const val OK = 200
        const val TIMEOUT_SECONDS = 30L
    }
}
