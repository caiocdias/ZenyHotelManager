package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.HeldIntentEvents
import com.zeny.hotel.payments.HeldIntentTestSupport
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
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
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID

/**
 * O pedido de recebimento Pix com a intenção segura e a confirmação dela pela conciliação (E29 do M7, D6): confirmada,
 * o recebimento entra no turno aberto do operador da cobrança (H4) ou fica "a alocar", `held` cai e o acerto deixa de
 * ser segurado.
 */
@IntegrationTest
@Import(
    IamTestConfiguration::class,
    MutableClockConfiguration::class,
    IntegratedProvidersTestConfiguration::class,
    HeldIntentEvents::class,
)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class HeldPixReceiptConfirmationTest(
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
    private val held =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a confirmed held intent is recorded in the shift of the operator and stops holding the settlement`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier, deposit = true)
            val intent = held.hold(intentOf(request))
            pix(folio, request, cashier)["held"].asBoolean() shouldBe true
            shouldThrow<DepositSettlementInProgressException> { settle(folio) }
            val item = held.item(intent)
            held.run(intent, listOf(item))

            val response = held.confirm(held.manager(), intent.id, item.id)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            awaitReceipt(request)
            val payment = paymentsOf(folio).single()
            assertSoftly {
                receipt(request).status shouldBe "RECORDED"
                payment.shiftId shouldBe shift
                payment.receivedBy shouldBe cashier.id
                payment.intentId shouldBe intent.id
                payment.deposit shouldBe true
                pix(folio, request, cashier)["chargeStatus"].asString() shouldBe "SUCCEEDED"
                pix(folio, request, cashier)["held"].asBoolean() shouldBe false
                settle(folio).folioId.value shouldBe folio
            }
        }

    @Test
    fun `a confirmed held intent without an open shift waits to be allocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            with(billing) { call(POST, "/api/v1/folios/$folio/close", admin).expect(OK) }
            val intent = held.hold(intentOf(request))
            val item = held.item(intent)
            held.run(intent, listOf(item))

            val response = held.confirm(held.manager(), intent.id, item.id)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            awaitReceipt(request)
            assertSoftly {
                receipt(request).status shouldBe "UNALLOCATED"
                paymentsOf(folio).size shouldBe 0
                pix(folio, request, cashier)["held"].asBoolean() shouldBe false
            }
        }

    private fun pix(
        folio: UUID,
        request: UUID,
        cashier: ReceiptRequestFixtures.Operator,
    ) = with(receipts.billing) {
        call(GET, "/api/v1/folios/$folio/receipt-requests/$request", cashier.auth).expect(OK)["pix"]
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
