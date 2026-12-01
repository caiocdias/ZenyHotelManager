package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport
import com.zeny.hotel.payments.CardPaymentsTestSupport
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * A liberação da caução integrada sem captura e o encerramento da conta (D3, D5 e D7b da E04 do M7): o `release-result`
 * TEF libera (também com a conta encerrada); o `release` Smart POS sai depois da transação e só a verificação libera,
 * sem `PaymentSucceeded`; captura e liberação concorrentes sobre a mesma caução deixam uma só e nenhum pedido de
 * recebimento órfão; a conta com caução integrada aberta não encerra (`409 FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION` com
 * `cardAuthorizationRequestIds`), e encerra com a caução liberada, recusada ou vencida.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.smart-pos.polling-enabled=false",
        ],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo; um cenário por critério
class CardAuthorizationRequestReleaseTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val properties: PaymentsProperties,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val terminal = CardPaymentsTestSupport(payments, jdbc)
    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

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

    private fun authorizationOf(id: UUID): UUID =
        jdbc
            .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id)
            .query(UUID::class.java)
            .single()

    /** Uma caução TEF de 500,00 pedida; com [approve], aprovada pelo terminal. Devolve o id do pedido. */
    private fun tef(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        approve: Boolean = true,
    ): UUID =
        with(billing) {
            val id =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests",
                    operator.auth,
                    mapOf("amount" to "500.00", "card" to mapOf("mode" to "TEF")),
                ).expect(201).uuid("id")
            if (approve) {
                payments.reportCardAuthorizationResult(
                    CardAuthorizationId(authorizationOf(id)),
                    terminal.approved(amount = "500.00", terminal = "T-01"),
                )
            }
            id
        }

    private fun orderCreated() {
        val body =
            """{"id":"$ORDER_ID","type":"point","status":"created","capture_mode":"manual",""" +
                """"external_reference":"{{jsonPath request.body '$.external_reference'}}",""" +
                """"total_amount":"{{jsonPath request.body '$.transactions.payments[0].amount'}}",""" +
                """"config":{"point":{"terminal_id":"{{jsonPath request.body '$.config.point.terminal_id'}}"}},""" +
                """"transactions":{"payments":[]}}"""
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(TerminalOperationTestSupport.ORDERS)).willReturn(
                aResponse()
                    .withStatus(CREATED)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
    }

    /** Uma caução Smart POS de 500,00 pedida pela API e aprovada pela verificação. */
    private fun smartPos(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        approve: Boolean = true,
    ): Pair<UUID, CardCaptureSmartPosTestSupport.Authorized> =
        with(billing) {
            orderCreated()
            val body = mapOf("amount" to "500.00", "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))
            val response = call(POST, "/api/v1/folios/$folio/card-authorization-requests", operator.auth, body)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val id = response.expect(CREATED).uuid("id")
            val authorizationId = CardAuthorizationId(authorizationOf(id))
            val authorized =
                CardCaptureSmartPosTestSupport.Authorized(
                    authorizationId,
                    ORDER_ID,
                    support.authorizations.reference(authorizationId),
                    newPaymentId(),
                )
            support.authorizations.stubOrder(
                ORDER_ID,
                authorizedOrder(
                    authorized.reference,
                    ORDER_ID,
                    amount = "500.00",
                    payment = authorizedPayment(authorized.paymentId, amount = "500.00"),
                ),
            )
            if (approve) checks.check(authorizationId) shouldBe TerminalCheckOutcome.Confirmed
            id to authorized
        }

    private fun releaseResult(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
        nsu: String = newNsu(),
        key: String = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/release-result",
            operator.auth,
            mapOf("terminalId" to "T-01", "nsu" to nsu, "amount" to "500.00", "approved" to true),
            key,
        )

    private fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    private fun release(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/release",
            operator.auth,
            null,
        )

    private fun capture(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
        amount: String = "300.00",
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
            operator.auth,
            mapOf("amount" to amount),
        )

    private fun read(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): JsonNode =
        with(billing) { call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator.auth).expect(200) }

    private fun close(folio: UUID): MockHttpServletResponse =
        billing.call(POST, "/api/v1/folios/$folio/close", billing.admin)

    private fun receiptRequestRows(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun canceledOrder(authorized: CardCaptureSmartPosTestSupport.Authorized) =
        order(authorized.reference, "canceled", authorized.orderId, amount = "500.00")

    @Test
    fun `an approved TEF release report releases the whole amount and a replay changes nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = tef(folio, cashier)
            val nsu = newNsu()

            val response = releaseResult(folio, id, cashier, nsu)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            response.expect(200)["outcome"].asString() shouldBe "RECORDED"
            val read = read(folio, id, cashier)
            read["status"].asString() shouldBe "RELEASED"
            read["releasedAmount"].asString() shouldBe "500.00"
            read["capturedAmount"].asString() shouldBe "0.00"
            releaseResult(folio, id, cashier, nsu).expect(200)["outcome"].asString() shouldBe "RECORDED"
            receiptRequestRows(folio) shouldBe 0L
        }

    @Test
    fun `the TEF release report works with the folio closed`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = tef(folio, cashier)
            clock.advance(properties.tef.preAuthorizationValidity + Duration.ofMinutes(1))
            close(folio).expect(200)["status"].asString() shouldBe "CLOSED"

            releaseResult(folio, id, cashier).expect(200)["outcome"].asString() shouldBe "RECORDED"

            read(folio, id, cashier)["status"].asString() shouldBe "RELEASED"
        }

    @Test
    fun `the release call on a TEF request is CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = tef(folio, cashier)

            release(folio, id, cashier).problem(422, "CARD_AUTHORIZATION_MODE_NOT_SUPPORTED")

            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `a release through another folio is 404 and reaches nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = receipts.cashier()
            val id = tef(folio, cashier)

            release(other, id, cashier).problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")
            releaseResult(other, id, cashier).problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")

            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `a Smart POS release is sent after the transaction and the verification releases it without a payment`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val (id, authorized) = smartPos(folio, cashier)
            support.authorizations.stubCancel(ORDER_ID, 200, canceledOrder(authorized))

            val response = release(folio, id, cashier)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            val sent = response.expect(200)
            sent["status"].asString() shouldBe "AUTHORIZED"
            sent["releaseStatus"].asString() shouldBe "SENT"
            support.authorizations.cancels(ORDER_ID) shouldBe 1
            support.authorizations.stubOrder(ORDER_ID, canceledOrder(authorized))

            checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed

            val read = read(folio, id, cashier)
            read["status"].asString() shouldBe "RELEASED"
            read["releasedAmount"].asString() shouldBe "500.00"
            receipts.paymentsOf(folio) shouldBe emptyList()
            receiptRequestRows(folio) shouldBe 0L
        }

    @Test
    fun `a capture after a requested release is CARD_RELEASE_IN_PROGRESS and leaves no receipt request`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val (id, authorized) = smartPos(folio, cashier)
            support.authorizations.stubCancel(ORDER_ID, 200, canceledOrder(authorized))
            release(folio, id, cashier).expect(200)

            capture(folio, id, cashier).problem(409, "CARD_RELEASE_IN_PROGRESS")

            receiptRequestRows(folio) shouldBe 0L
        }

    @Test
    fun `a release after a requested capture is CARD_CAPTURE_IN_PROGRESS`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val (id, authorized) = smartPos(folio, cashier)
            support.stubCapture(authorized, 200, support.capturedOrder(authorized))
            capture(folio, id, cashier).expect(CREATED)

            release(folio, id, cashier).problem(409, "CARD_CAPTURE_IN_PROGRESS")

            receiptRequestRows(folio) shouldBe 1L
        }

    @Test
    fun `a capture and a release at the same time leave one of them and no orphan receipt request`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val (id, authorized) = smartPos(folio, cashier)
            support.stubCapture(authorized, 200, support.capturedOrder(authorized))
            support.authorizations.stubCancel(ORDER_ID, 200, canceledOrder(authorized))
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val results =
                try {
                    val captured =
                        pool.submit(
                            Callable {
                                start.await()
                                capture(folio, id, cashier)
                            },
                        )
                    val released =
                        pool.submit(
                            Callable {
                                start.await()
                                release(folio, id, cashier)
                            },
                        )
                    start.countDown()
                    captured.get() to released.get()
                } finally {
                    pool.shutdown()
                }
            val (captureResponse, releaseResponse) = results

            val captureWon = captureResponse.status == CREATED
            withClue("${captureResponse.status} / ${releaseResponse.status}") {
                (captureWon xor (releaseResponse.status == 200)) shouldBe true
            }
            if (captureWon) {
                releaseResponse.problem(409, "CARD_CAPTURE_IN_PROGRESS")
                support.authorizations.stubOrder(ORDER_ID, support.capturedOrder(authorized))
            } else {
                captureResponse.problem(409, "CARD_RELEASE_IN_PROGRESS")
                support.authorizations.stubOrder(ORDER_ID, canceledOrder(authorized))
            }
            checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed

            read(folio, id, cashier)["status"].asString() shouldBe if (captureWon) "CAPTURED" else "RELEASED"
            receiptRequestRows(folio) shouldBe if (captureWon) 1L else 0L
        }

    @Test
    fun `closing a folio with an authorized integrated deposit is refused and a released one closes`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = tef(folio, cashier)

            val held = close(folio).problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")

            held["cardAuthorizationRequestIds"].values().map { it.asString() } shouldContainExactly
                listOf(id.toString())
            held["preAuthorizationIds"].values().map { it.asString() } shouldContainExactly emptyList()
            call(GET, "/api/v1/folios/$folio", admin).expect(200)["status"].asString() shouldBe "OPEN"

            releaseResult(folio, id, cashier).expect(200)
            close(folio).expect(200)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `a pending integrated deposit also holds the folio, and a declined one does not`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val pending = tef(folio, cashier, approve = false)
            close(folio)
                .problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")["cardAuthorizationRequestIds"]
                .values()
                .map { it.asString() } shouldContainExactly listOf(pending.toString())

            payments.reportCardAuthorizationResult(
                CardAuthorizationId(authorizationOf(pending)),
                terminal.declined(amount = "500.00", terminal = "T-01"),
            )

            close(folio).expect(200)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `an expired integrated deposit does not hold the folio`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            tef(folio, cashier)
            close(folio).problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")

            clock.advance(properties.tef.preAuthorizationValidity + Duration.ofMinutes(1))

            close(folio).expect(200)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `a pending TEF deposit with the report window gone still holds the folio`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val pending = tef(folio, cashier, approve = false)

            clock.advance(properties.tef.intentValidity + Duration.ofMinutes(1))

            close(folio)
                .problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")["cardAuthorizationRequestIds"]
                .values()
                .map { it.asString() } shouldContainExactly listOf(pending.toString())
        }

    @Test
    fun `a pending Smart POS deposit with the window gone still holds the folio`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val (id, _) = smartPos(folio, cashier, approve = false)

            clock.advance(properties.smartPos.intentValidity + Duration.ofMinutes(1))

            close(folio)
                .problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")["cardAuthorizationRequestIds"]
                .values()
                .map { it.asString() } shouldContainExactly listOf(id.toString())
        }

    @Test
    fun `an expired Smart POS deposit still reserves the amount and holds the folio until released`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val (id, _) = smartPos(folio, cashier)

            clock.advance(properties.smartPos.preAuthorizationValidity + Duration.ofMinutes(1))

            read(folio, id, cashier)["status"].asString() shouldBe "EXPIRED"
            close(folio)
                .problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")["cardAuthorizationRequestIds"]
                .values()
                .map { it.asString() } shouldContainExactly listOf(id.toString())
        }

    private companion object {
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val CREATED = 201
        const val NSU_LENGTH = 14
    }
}
