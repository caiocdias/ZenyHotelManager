package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.ReceiptRequestCharges
import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalOperationView
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor

/**
 * Lacunas da E22 do M7 apontadas pelas revisões (T2-M1): o provedor de cartão sem conexão (`422
 * PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`), a lista da conta com os campos do Smart POS, o cancelamento no terminal na
 * leitura e "nada gravado" também em `payments.payment_intent` e `payments.terminal_operation` nas recusas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo; um cenário por critério
class SmartPosReceiptGapsTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val service: ReceiptRequestService,
    @Autowired private val clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val billing get() = receipts.billing

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun read(
        folio: UUID,
        request: UUID,
    ) = with(billing) { call(GET, "/api/v1/folios/$folio/receipt-requests/$request", admin).expect(OK) }

    private fun requestsOf(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun rows(
        table: String,
        folio: UUID,
    ): Long =
        jdbc
            .sql(
                if (table == "payments.payment_intent") {
                    "SELECT count(*) FROM payments.payment_intent WHERE target_id = :id"
                } else {
                    "SELECT count(*) FROM payments.terminal_operation o JOIN payments.payment_intent i " +
                        "ON i.id = o.intent_id WHERE i.target_id = :id"
                },
            ).param("id", folio)
            .query(Long::class.java)
            .single()

    @Test
    fun `without a connected card provider a Smart POS request is 422 and nothing is written`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            jdbc.resetFakePspSettings()
            smartPos.stubNextOrder()

            smartPos.call(folio, cashier.auth).problem(422, "PAYMENT_CARD_PROVIDER_NOT_CONFIGURED")

            requestsOf(folio) shouldBe 0L
            rows("payments.payment_intent", folio) shouldBe 0L
            rows("payments.terminal_operation", folio) shouldBe 0L
            FakePspServed.count("POST", "${FakePspTestServer.BASE_PATH}/v1/orders") shouldBe 0
        }

    @Test
    fun `refused Smart POS requests leave no intent nor terminal operation`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            smartPos.stubNextOrder()

            listOf(
                smartPos.body(terminal = null),
                smartPos.body(mode = "TEF"),
                smartPos.body(terminal = "POS-9"),
                smartPos.body(terminal = TEST_PAN),
            ).forEach { smartPos.call(folio, cashier.auth, it).status shouldBe 400 }

            rows("payments.payment_intent", folio) shouldBe 0L
            rows("payments.terminal_operation", folio) shouldBe 0L
        }

    @Test
    fun `the list of the folio shows the Smart POS fields of each request`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)

            val item = listAll("/api/v1/folios/$folio/receipt-requests").single { it.uuid("id") == requested.id }

            item["card"]["mode"].asString() shouldBe "SMART_POS"
            item["card"]["terminalId"].asString() shouldBe "POS-1"
            item["card"]["chargeStatus"].asString() shouldBe "PENDING"
            item["card"]["requestStatus"].asString() shouldBe "SENT"
            item["card"]["held"].asBoolean() shouldBe false
        }

    @Test
    fun `a cancel at the terminal is read as FAILED and the request keeps awaiting the payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            smartPos.stubOrder(requested, smartPos.order(requested, "canceled"))

            checks.check(requested.intentId)

            val read = call(GET, "/api/v1/folios/$folio/receipt-requests/${requested.id}", admin).expect(OK)
            read["status"].asString() shouldBe "AWAITING_PAYMENT"
            read["card"]["chargeStatus"].asString() shouldBe "FAILED"
            receipts.paymentsOf(folio).shouldBeEmpty()
        }

    @Test
    fun `a repeated notice of a confirmed order queries the provider again and keeps one payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment()))

            checks.check(requested.intentId)
            receipts.awaitListener(requested.intentId.value) shouldBe "COMPLETED"
            val first = smartPos.queries(requested)
            checks.check(requested.intentId)

            first shouldBe 1
            smartPos.queries(requested) shouldBe 2
            receipts.paymentsOf(folio).size shouldBe 1
        }

    private companion object {
        const val OK = 200
        const val TEST_PAN = "4111111111111111"
    }
}
