package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.billing.application.ActiveCardAuthorizationRequests
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.HeldCardAuthorizationTestSupport
import com.zeny.hotel.payments.HeldIntentEvents
import com.zeny.hotel.payments.HeldIntentTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.ahead
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor

/**
 * A pré-autorização Smart POS segura resolvida pela E30 do M7 deixa de segurar a conta: a caução pendente segura
 * encerrada deixa a conta encerrar e o acerto andar; a captura segura confirmada vira recebimento no turno de quem a
 * pediu (H4), uma vez só; a caução vencida que segurava valor, encerrada com a order cancelada, sai da etapa 600 do
 * fechamento e deixa a conta encerrar.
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
@Suppress("LongParameterList") // os beans do fluxo
class HeldCardAuthorizationFolioTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val billingApi: BillingApi,
    @Autowired private val active: ActiveCardAuthorizationRequests,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val captures = CardCaptureSmartPosTestSupport(payments, jdbc, checks)
    private val held =
        HeldIntentTestSupport(
            iam,
            mockMvc,
            jsonMapper,
            jdbc,
            store,
            intents,
            transactions,
            discrepancies,
            HeldIntentEvents(),
        )
    private val support = HeldCardAuthorizationTestSupport(held, jdbc, store)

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

    /** Uma caução Smart POS de 500,00 pedida pela conta; com [approve], aprovada pela verificação. */
    private fun deposit(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        approve: Boolean = true,
    ): Pair<UUID, CardCaptureSmartPosTestSupport.Authorized> =
        with(billing) {
            orderCreated()
            val body = mapOf("amount" to "500.00", "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))
            val id =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests",
                    operator.auth,
                    body,
                ).expect(CREATED).uuid("id")
            val authorizationId =
                CardAuthorizationId(
                    jdbc
                        .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
                        .param("id", id)
                        .query(UUID::class.java)
                        .single(),
                )
            val authorized =
                CardCaptureSmartPosTestSupport.Authorized(
                    authorizationId,
                    ORDER_ID,
                    captures.authorizations.reference(authorizationId),
                    newPaymentId(),
                )
            if (approve) {
                captures.authorizations.stubOrder(
                    ORDER_ID,
                    authorizedOrder(
                        authorized.reference,
                        ORDER_ID,
                        amount = "500.00",
                        payment = authorizedPayment(authorized.paymentId, amount = "500.00"),
                    ),
                )
                checks.check(authorizationId) shouldBe TerminalCheckOutcome.Confirmed
            }
            id to authorized
        }

    private fun close(folio: UUID): MockHttpServletResponse =
        billing.call(POST, "/api/v1/folios/$folio/close", billing.admin)

    private fun canceled(authorized: CardCaptureSmartPosTestSupport.Authorized) =
        captures.authorizations.stubOrder(
            ORDER_ID,
            order(authorized.reference, status = "canceled", id = ORDER_ID, amount = "500.00"),
        )

    private fun closeHeld(authorized: CardCaptureSmartPosTestSupport.Authorized) {
        val response =
            support.close(held.manager(), authorized.id, support.run(support.authorizationOf(authorized.id)))
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
    }

    @Test
    fun `a held pending deposit holds the folio and the settlement until it is closed`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val (id, authorized) = deposit(folio, cashier, approve = false)
            support.hold(authorized.id, "MISMATCH")
            close(folio)
                .problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")["cardAuthorizationRequestIds"]
                .values()
                .map { it.asString() } shouldContainExactly listOf(id.toString())
            shouldThrow<DepositSettlementInProgressException> {
                transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) }
            }

            canceled(authorized)
            closeHeld(authorized)

            transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) }
            close(folio).expect(200)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `a held capture confirmed by the reconciliation becomes the receipt in the shift once`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val shift = openShift(cashier.auth)
            val (id, authorized) = deposit(folio, cashier)
            captures.stubCapture(authorized, 200, captures.capturedOrder(authorized))
            val receipt =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "300.00"),
                ).expect(CREATED).uuid("id")
            support.hold(authorized.id, "UNKNOWN_STATE")
            captures.authorizations.stubOrder(ORDER_ID, captures.capturedOrder(authorized))
            val auth = support.authorizationOf(authorized.id)
            val item = support.cardItem(auth, authorized.paymentId, amount = "300.00")

            val response = support.confirm(held.manager(), authorized.id, support.run(auth, listOf(item)), item.id)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            receipts.awaitListener(receipts.intentOf(receipt)) shouldBe "COMPLETED"
            receipts.receipt(receipt).status shouldBe "RECORDED"
            val payment = receipts.paymentsOf(folio).single()
            payment.amount shouldBe "300.00"
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
        }

    @Test
    fun `an expired held deposit closed with the order canceled leaves the end of day and the folio`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val (id, authorized) = deposit(folio, cashier)
            support.hold(authorized.id, "MISMATCH")
            clock.ahead(properties.smartPos.preAuthorizationValidity + Duration.ofMinutes(1)) {
                val now = clock.instant()
                active.expiring(now - Duration.ofDays(1), now + Duration.ofDays(1)).map { it.id.value } shouldContain id
                close(folio).problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")

                canceled(authorized)
                closeHeld(authorized)

                active.expiring(now - Duration.ofDays(1), now + Duration.ofDays(1)).map { it.id.value } shouldNotContain
                    id
                close(folio).expect(200)["status"].asString() shouldBe "CLOSED"
            }
        }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val ORDER_ID = TerminalOperationTestSupport.ORDER_ID
    }
}
