package com.zeny.hotel.frontdesk

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.billing.ReceiptRequestFixtures
import com.zeny.hotel.billing.RefundRequestFixtures
import com.zeny.hotel.billing.RefundResultFixtures
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentFixtures
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentRequestSendFixtures
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.shared.LimitValue
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A caução Pix e a devolução do excedente no acerto (D5 da M7 E27), de ponta a ponta contra o `FAKE_PSP`: a caução Pix
 * ainda não paga segura o acerto; paga (pela consulta ao provedor, E15) e com a conta credora, o acerto sugere a
 * devolução pelo recebimento Pix sem gravar reembolso; o cliente pede a sugestão pela E17 (com a aprovação de
 * superior), e até a devolução confirmada o check-out é recusado pelo saldo e o acerto pelo reembolso em andamento;
 * confirmada, a linha de reembolso zera a conta e o check-out passa. O reembolso e o recebimento "a alocar" seguram o
 * acerto, e dois acertos simultâneos devolvem as mesmas sugestões.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, InventoryTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um passo por cenário
class FrontdeskPixDepositSettlementTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val hotelApi: HotelApi,
    @Autowired roomsApi: RoomsApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired clock: MutableClock,
    @Autowired receiptListener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val frontdesk = FrontdeskTestSupport(iam, support, hotelApi, roomsApi, jsonMapper)
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, receiptListener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, listeners)
    private val billing: BillingTestSupport = support.billing
    private val today: LocalDate get() = hotelApi.currentBusinessDate()

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: caução pendente, paga, sugestão, pedido, aprovação, devolução e saída
    fun `a Pix deposit above the charges is suggested back, refunded through the refund request and checks out`(): Unit =
        with(billing) {
            val desk = operator()
            openShift(desk.auth)
            val stay = checkedInWithPix(desk)

            val pending = settle(stay, desk).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
            ids(pending, "receiptRequestIds") shouldBe listOf(stay.receipt)
            support.postings(stay.folio) shouldBe emptyList()

            paid(stay)
            val folio = settle(stay, desk).expect(200)["folios"].values().single()

            folio["balance"].asString() shouldBe "-180.00"
            folio["captures"].values().toList() shouldBe emptyList()
            val suggestion = folio["refundSuggestions"].values().single()
            suggestion["paymentId"].asString() shouldBe stay.payment().toString()
            suggestion["amount"].asString() shouldBe "180.00"
            folio["remaining"].asString() shouldBe "0.00"
            refunds.requestRows(stay.folio) shouldBe 0L
            refunds.puts() shouldBe 0

            // O operador não cobre o reembolso: pede, recebe a aprovação de superior e repete com o token.
            val required =
                refunds.request(stay.folio, stay.payment(), "180.00", desk.auth).problem(403, "APPROVAL_REQUIRED")
            val token = refunds.approve(desk, required, refunds.approver()).expect(201)["approvalToken"].asString()
            val asked = refunds.request(stay.folio, stay.payment(), "180.00", desk.auth, approvalToken = token)
            val request = asked.expect(201).uuid("id")

            checkOut(stay).problem(409, "FOLIO_BALANCE_NOT_ZERO")
            ids(settle(stay, desk).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS"), "refundRequestIds") shouldBe
                listOf(request)

            results.confirmByProvider(request) shouldBe "COMPLETED"

            results.refundLines(stay.folio).single().amount shouldBe "180.00"
            balance(stay.folio) shouldBe "0.00"
            checkOut(stay).expect(200)["reservation"]["status"].asString() shouldBe "CHECKED_OUT"
        }

    @Test
    fun `a refund confirmed but unallocated holds the settlement with no new suggestion`(): Unit =
        with(billing) {
            val desk = operator(refund = true)
            openShift(desk.auth)
            val stay = checkedInWithPix(desk)
            paid(stay)
            settle(stay, desk).expect(200)
            val request = results.ask(stay.folio, stay.payment(), "180.00", desk)
            results.closeShift(results.openShiftOf(desk), desk.auth).status shouldBe OK

            results.confirmByProvider(request) shouldBe "COMPLETED"

            results.row(request).status shouldBe "UNALLOCATED"
            val problem = settle(stay, desk).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
            ids(problem, "refundRequestIds") shouldBe listOf(request)
            ids(problem, "receiptRequestIds") shouldBe emptyList()
            refunds.requestRows(stay.folio) shouldBe 1L
        }

    @Test
    fun `an unallocated Pix receipt holds the settlement and is never suggested`(): Unit =
        with(billing) {
            val desk = operator()
            openShift(desk.auth)
            val stay = checkedInWithPix(desk)
            results.closeShift(results.openShiftOf(desk), desk.auth).status shouldBe OK

            paid(stay)

            receipts.receipt(stay.receipt).status shouldBe "UNALLOCATED"
            val problem = settle(stay, desk).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
            ids(problem, "receiptRequestIds") shouldBe listOf(stay.receipt)
            problem["folios"].shouldBeNullOrMissing()
        }

    @Test
    fun `two simultaneous settlements with a credit return the same suggestions and request no refund`(): Unit =
        with(billing) {
            val desk = operator()
            openShift(desk.auth)
            val stay = checkedInWithPix(desk)
            paid(stay)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val responses =
                try {
                    List(2) {
                        pool.submit(
                            Callable {
                                start.await()
                                settle(stay, desk)
                            },
                        )
                    }.also { start.countDown() }
                        .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }

            val suggestions =
                responses.map { response ->
                    response.expect(200)["folios"][0]["refundSuggestions"].values().map {
                        it["paymentId"].asString() to it["amount"].asString()
                    }
                }
            suggestions[0] shouldBe listOf(stay.payment().toString() to "180.00")
            suggestions[1] shouldBe suggestions[0]
            refunds.requestRows(stay.folio) shouldBe 0L
            support.postings(stay.folio).size shouldBe 1
        }

    // --- Apoio ----------------------------------------------------------------------------------------------------

    private inner class PixStay(
        val id: UUID,
        val folio: UUID,
        val receipt: UUID,
    ) {
        fun payment(): UUID = receipts.paymentsOf(folio).single().id
    }

    /**
     * Uma reserva de hoje (day use) num plano de 320,00 a noite para dois adultos, com o check-in feito por [desk]
     * com a caução `PIX` de 500,00 (o turno de [desk] aberto).
     */
    private fun checkedInWithPix(desk: RefundRequestFixtures.Requester): PixStay {
        val (type, rooms) = support.inventory.roomTypeWithRooms(1, today)
        val plan = support.plan(listOf(type))
        support.setPrices(plan.id, listOf(type), today, today.plusDays(PRICED_DAYS), twoAdults = NIGHT)
        val stay = frontdesk.Stay(type, rooms, plan.id)
        val holder = frontdesk.guest()
        val booked = stay.book(holder, departure = today)
        stay.ready()
        val body =
            mapOf(
                "guests" to
                    listOf(
                        mapOf(
                            "guestId" to holder,
                            "primary" to true,
                            "travelReason" to "LAZER",
                            "transportMode" to "AUTOMOVEL",
                        ),
                    ),
                "deposit" to mapOf("method" to "PIX", "amount" to DEPOSIT),
            )
        val response =
            with(billing) { call(POST, "/api/v1/reservations/${booked.id}/check-in", desk.auth, body).expect(200) }
        return PixStay(booked.id, booked.folio, with(billing) { response["deposit"].uuid("receiptRequestId") })
    }

    /** A cobrança da caução paga no `FAKE_PSP` e confirmada pela consulta (E15); espera o registro na conta. */
    private fun paid(stay: PixStay) {
        val intent = receipts.intentOf(stay.receipt)
        val txid = payments.pixCharge(PaymentIntentId(intent)).shouldNotBeNull().txid
        val payment = FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), txid, DEPOSIT)
        FakePspServed.stub(
            "GET",
            PaymentRequestSendFixtures.chargePath(txid),
            OK,
            FakePspTestServer.charge(txid, "CONCLUIDA", DEPOSIT, "[$payment]"),
        )
        checks.check(PaymentIntentId(intent)) shouldBe PixCheckOutcome.Confirmed
        receipts.awaitListener(intent) shouldBe "COMPLETED"
    }

    /** Uma cobrança de [DEPOSIT] que o `FAKE_PSP` aceita para qualquer `txid`. */
    private fun stubCreateAnyCharge() {
        FakePspTestServer.server.stubFor(
            put(urlPathMatching("${FakePspTestServer.BASE_PATH}/cob/.+"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .willReturn(
                    aResponse()
                        .withStatus(CREATED)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody(FakePspTestServer.charge(TXID_TEMPLATE, "ATIVA", DEPOSIT)),
                ),
        )
    }

    /** Quem faz o check-in, o acerto e o check-out, opera o caixa e lê as contas; com [refund], também reembolsa. */
    private fun operator(refund: Boolean = false): RefundRequestFixtures.Requester {
        val grants =
            listOf(
                frontdesk.grant(FrontdeskPermissions.STAYS_CHECK_IN),
                frontdesk.grant(FrontdeskPermissions.STAYS_CHECK_OUT),
                billingGrant(BillingPermissions.PAYMENTS_RECEIVE),
                billingGrant(BillingPermissions.CASHIER_OPERATE),
                billingGrant(BillingPermissions.FOLIOS_READ),
            ) + if (refund) listOf(unlimitedRefund()) else emptyList()
        return RefundRequestFixtures.Requester(iam.createUserWith(*grants.toTypedArray()))
    }

    private fun billingGrant(code: PermissionCode) = TestGrant(BillingTestSupport.definition(code), ALL)

    private fun unlimitedRefund() =
        TestGrant(
            BillingTestSupport.definition(BillingPermissions.PAYMENTS_REFUND),
            ALL,
            mapOf(BillingPermissions.MAX_AMOUNT to LimitValue.Unlimited),
        )

    private fun settle(
        stay: PixStay,
        desk: RefundRequestFixtures.Requester,
    ) = frontdesk.Response(
        billing.call(POST, "/api/v1/reservations/${stay.id}/deposit-settlement", desk.auth, null),
    )

    private fun checkOut(
        stay: PixStay,
        auth: RequestPostProcessor = iam.asAdmin(),
    ) = frontdesk.Response(
        billing.call(POST, "/api/v1/reservations/${stay.id}/check-out", auth, null, UuidV7.generate().toString()),
    )

    private fun ids(
        problem: JsonNode,
        field: String,
    ): List<UUID> = problem[field].values().map { UUID.fromString(it.asString()) }

    private fun JsonNode?.shouldBeNullOrMissing() {
        (this == null || isNull || isMissingNode) shouldBe true
    }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val TXID_TEMPLATE = "{{request.pathSegments.[3]}}"
        const val NIGHT = "320.00"
        const val DEPOSIT = "500.00"
        const val PRICED_DAYS = 10L
        const val TIMEOUT_SECONDS = 60L
    }
}
