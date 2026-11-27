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
 * O pedido de recebimento Smart POS (D3 e D4 da E22 do M7): `card: {mode: SMART_POS, terminal}` cria a intenção no
 * provedor de cartão e envia a order ao terminal; a leitura antes da venda mostra o modo, o apelido, `chargeStatus`,
 * `requestStatus` e `held`; sem terminal no Smart POS, com terminal no TEF, apelido desconhecido ou com cara de PAN, o
 * pedido é recusado sem gravar nada; o envio que falha depois de a intenção existir responde `201` com o envio
 * pendente; o `card-result` de um pedido Smart POS é `409 RECEIPT_REQUEST_NOT_TEF`; a recusa e o vencimento no
 * terminal aparecem na leitura com o pedido `AWAITING_PAYMENT`. No mesmo contexto dos testes do webhook do terminal.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo; um cenário por critério
class SmartPosReceiptRequestTest(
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

    @Test
    fun `a Smart POS request sends the order and the read before the sale shows the terminal and the sending`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val orderId = smartPos.stubNextOrder()

            val response = smartPos.call(folio, cashier.auth)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val created = response.expect(CREATED)
            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["pix"].isNull shouldBe true
            val card = created["card"]
            card["mode"].asString() shouldBe "SMART_POS"
            card["terminalId"].asString() shouldBe "POS-1"
            card["acquirer"].isNull shouldBe true
            card["verification"].isNull shouldBe true
            card["chargeStatus"].asString() shouldBe "PENDING"
            card["requestStatus"].asString() shouldBe "SENT"
            card["held"].asBoolean() shouldBe false
            response.getContentAsString(Charsets.UTF_8) shouldNotContain TERMINAL_REMOTE_ID
            val id = created.uuid("id")
            payments.terminalOperation(PaymentIntentId(receipts.intentOf(id)))?.terminal shouldBe "POS-1"
            jdbc
                .sql("SELECT remote_ref FROM payments.provider_request WHERE payment_intent_id = :id")
                .param("id", receipts.intentOf(id))
                .query(String::class.java)
                .single() shouldBe orderId
            read(folio, id)["card"]["requestStatus"].asString() shouldBe "SENT"
            receipts.paymentsOf(folio).shouldBeEmpty()
        }

    @Test
    fun `a TEF request shows the charge status and no sending nor held`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)

            val created = smartPos.call(folio, cashier.auth, smartPos.body(terminal = null, mode = "TEF")).expect(201)

            created["card"]["mode"].asString() shouldBe "TEF"
            created["card"]["chargeStatus"].asString() shouldBe "PENDING"
            created["card"]["requestStatus"].isNull shouldBe true
            created["card"]["held"].isNull shouldBe true
        }

    @Test
    fun `the terminal is required in Smart POS, refused in TEF and checked, with nothing recorded`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            smartPos.stubNextOrder()

            listOf(
                "Smart POS sem terminal" to smartPos.body(terminal = null),
                "TEF com terminal" to smartPos.body(mode = "TEF"),
                "terminal número" to smartPos.body(terminal = 1),
                "terminal fora do formato" to smartPos.body(terminal = "pos 1"),
            ).forEach { (name, body) ->
                withClue(name) {
                    val problem = smartPos.call(folio, cashier.auth, body).problem(400, "VALIDATION_FAILED")
                    problem["errors"][0]["field"].asString() shouldBe "card.terminal"
                }
            }
            val unknown =
                smartPos
                    .call(
                        folio,
                        cashier.auth,
                        smartPos.body(terminal = "POS-9"),
                    ).problem(400, "CARD_TERMINAL_UNKNOWN")
            unknown["errors"][0]["field"].asString() shouldBe "card.terminal"
            val pan = smartPos.call(folio, cashier.auth, smartPos.body(terminal = TEST_PAN))
            pan.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            pan.getContentAsString(Charsets.UTF_8) shouldNotContain TEST_PAN
            requestsOf(folio) shouldBe 0L
            FakePspServed.count("POST", "${FakePspTestServer.BASE_PATH}/v1/orders") shouldBe 0
        }

    @Test
    fun `a send that fails after the intent exists answers 201 with the sending pending`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            smartPos.stubNextOrder(status = UNAVAILABLE)

            val response = smartPos.call(folio, cashier.auth)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val card = response.expect(CREATED)["card"]
            card["mode"].asString() shouldBe "SMART_POS"
            card["requestStatus"].asString() shouldBe "PENDING"
            card["chargeStatus"].asString() shouldBe "PENDING"
        }

    @Test
    fun `an exception of the send never escapes and the reread shows the sending pending`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier, createStatus = UNAVAILABLE)
            val sent = mutableListOf<PaymentIntentId>()
            val exploding =
                object : PaymentsApi by payments {
                    override fun sendTerminalOperation(intentId: PaymentIntentId): TerminalOperationView {
                        sent += intentId
                        error("provedor fora do ar")
                    }
                }
            val charges = ReceiptRequestCharges(exploding, service)
            val fallback = service.reread(ReceiptRequestId(requested.id))

            val view = charges.send(ReceiptRequestId(requested.id), fallback)

            sent shouldBe listOf(requested.intentId)
            view.card?.requestStatus shouldBe ReceiptChargeSending.PENDING
        }

    @Test
    fun `card-result on a Smart POS request is 409 RECEIPT_REQUEST_NOT_TEF and reports nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            val report =
                mapOf(
                    "terminalId" to "POS-1",
                    "nsu" to "NSU0001",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "approved" to true,
                )

            call(POST, "/api/v1/folios/$folio/receipt-requests/${requested.id}/card-result", cashier.auth, report)
                .problem(409, "RECEIPT_REQUEST_NOT_TEF")

            payments.cardTransactions(requested.intentId).shouldBeEmpty()
            payments.intent(requested.intentId)?.status?.name shouldBe "PENDING"
        }

    @Test
    fun `a decline at the terminal shows FAILED and the request keeps awaiting the payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            smartPos.stubOrder(requested, smartPos.order(requested, "failed"))

            checks.check(requested.intentId)

            val read = read(folio, requested.id)
            read["status"].asString() shouldBe "AWAITING_PAYMENT"
            read["card"]["chargeStatus"].asString() shouldBe "FAILED"
            read["card"]["terminalId"].asString() shouldBe "POS-1"
            receipts.paymentsOf(folio).shouldBeEmpty()
        }

    @Test
    fun `an expiry at the terminal shows EXPIRED and the request keeps awaiting the payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier, smartPos.body(expiresInMinutes = 1))
            smartPos.stubOrder(requested, smartPos.order(requested, "at_terminal"))
            clock.advance(Duration.ofMinutes(4))

            checks.check(requested.intentId) shouldBe TerminalCheckOutcome.Expired

            val read = read(folio, requested.id)
            read["status"].asString() shouldBe "AWAITING_PAYMENT"
            read["card"]["chargeStatus"].asString() shouldBe "EXPIRED"
            receipts.paymentsOf(folio).shouldBeEmpty()
        }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val UNAVAILABLE = 503
        const val TEST_PAN = "4111111111111111"
        const val TERMINAL_REMOTE_ID = "PAX_A910__SMARTPOS1234567890"
    }
}
