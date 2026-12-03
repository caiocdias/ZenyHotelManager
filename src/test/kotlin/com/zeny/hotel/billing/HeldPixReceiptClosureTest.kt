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
import com.zeny.hotel.payments.PaymentIntentFixtures
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
import java.time.Instant
import java.util.UUID

/**
 * O pedido de recebimento Pix com a intenção segura e o encerramento dela (E29 do M7, D3): segura, o pedido mostra
 * `held` e segura o acerto; encerrada pelo `AMOUNT_MISMATCH` (o dinheiro pode ter saído), a cobrança fica `FAILED` e
 * `held`, e o acerto segue; encerrada pelo `DUPLICATE_END_TO_END_ID` (o dinheiro tem dono), `held` cai.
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
class HeldPixReceiptClosureTest(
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
    @Autowired private val intents: PaymentIntentStore,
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
    fun `an amount mismatch closed keeps held and lets the settlement go on`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier, deposit = true)
            val intent = held.hold(intentOf(request))

            pix(folio, request, cashier).let {
                it["chargeStatus"].asString() shouldBe "PENDING"
                it["held"].asBoolean() shouldBe true
            }
            shouldThrow<DepositSettlementInProgressException> { settle(folio) }.receiptRequestIds.size shouldBe 1

            val run =
                held.run(
                    intent,
                    listOf(held.item(intent, amount = "90.00", endToEndId = held.observedEndToEnd(intent.id))),
                )
            val response = held.close(held.manager(), intent.id, run)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }

            assertSoftly {
                pix(folio, request, cashier)["chargeStatus"].asString() shouldBe "FAILED"
                pix(folio, request, cashier)["held"].asBoolean() shouldBe true
                settle(folio).folioId.value shouldBe folio
            }
        }

    @Test
    fun `a duplicate closed with the money on another intent stops being held`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier, deposit = true)
            val intent = held.hold(intentOf(request), ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
            val endToEndId = PaymentIntentFixtures.endToEndId()
            val other = held.fixtures.succeeded(intent.amount, endToEndId)
            val run = held.run(intent, listOf(held.matched(intent, other.id.value, endToEndId)))

            val response = held.close(held.manager(), intent.id, run)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            pix(folio, request, cashier).let {
                it["chargeStatus"].asString() shouldBe "FAILED"
                it["held"].asBoolean() shouldBe false
            }
        }

    @Test
    fun `a failed intent with a holding divergence and no resolution stays held`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            val intent = held.hold(intentOf(request))
            transactions.executeWithoutResult {
                checkNotNull(
                    intents.intentForUpdate(PaymentIntentId(intent.id)),
                ).markFailed("PROVIDER_REJECTED", Instant.now())
            }

            pix(folio, request, cashier).let {
                it["chargeStatus"].asString() shouldBe "FAILED"
                it["held"].asBoolean() shouldBe true
            }
        }

    private fun pix(
        folio: UUID,
        request: UUID,
        cashier: ReceiptRequestFixtures.Operator,
    ) = with(receipts.billing) {
        call(GET, "/api/v1/folios/$folio/receipt-requests/$request", cashier.auth).expect(OK)["pix"]
    }

    private fun settle(folio: UUID) =
        checkNotNull(transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) })

    private companion object {
        const val OK = 200
    }
}
