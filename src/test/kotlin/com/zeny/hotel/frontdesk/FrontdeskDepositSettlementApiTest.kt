package com.zeny.hotel.frontdesk

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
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
 * O acerto da caução por cartão antes do check-out (D2 e D3 da M7 E27): lança as cobranças pendentes, captura das
 * cauções só o saldo devido de cada conta e libera as que sobram, sob a trava da conta; o check-out seguinte encontra
 * saldo zero. Repetido ou concorrente com a captura ainda pendente, `409 DEPOSIT_SETTLEMENT_IN_PROGRESS`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, InventoryTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass") // um cenário por critério do acerto; os beans do fluxo
class FrontdeskDepositSettlementApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val hotelApi: HotelApi,
    @Autowired roomsApi: RoomsApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val frontdesk = FrontdeskTestSupport(iam, support, hotelApi, roomsApi, jsonMapper)
    private val billing = support.billing
    private val terminal = TerminalAuthorizationTestSupport(payments, jdbc)
    private val smartPosCapture = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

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

    // --- TEF ------------------------------------------------------------------------------------------------------

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: caução, acerto, captura no terminal e check-out
    fun `a TEF deposit captures only the balance, the terminal confirms it and the check-out finds zero`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")

            val settled = settle(stay, cashier).expect(200)

            val folio = settled["folios"].values().single()
            folio["folioId"].asString() shouldBe stay.folio.toString()
            folio["balance"].asString() shouldBe "300.00"
            folio["remaining"].asString() shouldBe "0.00"
            folio["releases"].values().toList() shouldBe emptyList()
            folio["refundSuggestions"].values().toList() shouldBe emptyList()
            val capture = folio["captures"].values().single()
            capture["cardAuthorizationRequestId"].asString() shouldBe stay.deposit.toString()
            capture["mode"].asString() shouldBe "TEF"
            capture["amount"].asString() shouldBe "300.00"
            val receipt = capture.uuid("receiptRequestId")

            reportCapture(stay, receipt, cashier, "300.00").expect(200)["outcome"].asString() shouldBe "RECORDED"
            awaitBalance(stay.folio, "0.00")
            val read = readDeposit(stay)
            read["status"].asString() shouldBe "CAPTURED"
            read["capturedAmount"].asString() shouldBe "300.00"
            read["releasedAmount"].asString() shouldBe "200.00"

            val checkedOut = checkOut(stay, cashier)
            withClue(checkedOut.getContentAsString(Charsets.UTF_8)) { checkedOut.status shouldBe 200 }
            support.status(stay.id) shouldBe "CHECKED_OUT"
            folio(stay.folio)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `a repeated settlement with the capture pending is DEPOSIT_SETTLEMENT_IN_PROGRESS with the receipt`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            val receipt = settle(stay, cashier).expect(200)["folios"][0]["captures"][0].uuid("receiptRequestId")

            val problem = settle(stay, cashier).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")

            problem["receiptRequestIds"].values().map { it.asString() } shouldBe listOf(receipt.toString())
            captureReceipts(stay.folio) shouldBe 1L
        }

    @Test
    fun `two simultaneous settlements capture once and the other is DEPOSIT_SETTLEMENT_IN_PROGRESS`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")

            val responses = concurrently({ settle(stay, cashier) }, { settle(stay, cashier) })

            responses.map { it.status }.sorted() shouldBe listOf(200, 409)
            responses.single { it.status == 409 }.problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
            captureReceipts(stay.folio) shouldBe 1L
        }

    @Test
    fun `a TEF deposit with a zero balance is listed for the terminal and the check-out waits for the release`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)

            val folio = settle(stay, cashier).expect(200)["folios"].values().single()

            folio["captures"].values().toList() shouldBe emptyList()
            val release = folio["releases"].values().single()
            release["cardAuthorizationRequestId"].asString() shouldBe stay.deposit.toString()
            release["mode"].asString() shouldBe "TEF"
            release["action"].asString() shouldBe "TERMINAL_RELEASE"
            // Nada foi pedido ao `payments`: a pré-autorização segue AUTHORIZED, sem liberação nem captura.
            val read = payments.cardAuthorization(authorizationOf(stay)).shouldNotBeNull()
            read.status shouldBe CardAuthorizationStatus.AUTHORIZED
            read.releasedAmount shouldBe Money.ZERO
            read.captureIntentId shouldBe null
            terminalReports(authorizationOf(stay)) shouldBe 1L
            checkOut(stay, cashier).problem(409, "FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION")
        }

    @Test
    fun `a capture declined on the terminal does not hold a new settlement`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            val first = settle(stay, cashier).expect(200)["folios"][0]["captures"][0].uuid("receiptRequestId")
            billing
                .call(
                    POST,
                    "/api/v1/folios/${stay.folio}/receipt-requests/$first/card-result",
                    cashier.auth,
                    mapOf("terminalId" to "T-01", "amount" to "300.00", "approved" to false, "declineCode" to "51"),
                ).expect(200)["outcome"]
                .asString() shouldBe "DECLINED"

            val again = settle(stay, cashier).expect(200)["folios"][0]["captures"].values().single()

            again["amount"].asString() shouldBe "300.00"
            (again.uuid("receiptRequestId") == first) shouldBe false
            captureReceipts(stay.folio) shouldBe 2L
        }

    @Test
    fun `a capture left to allocate holds the settlement with the receipt`(): Unit =
        with(billing) {
            val cashier = operator(shift = false)
            val shift = openShift(cashier.auth)
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            val receipt = settle(stay, cashier).expect(200)["folios"][0]["captures"][0].uuid("receiptRequestId")
            call(POST, "/api/v1/cashier-shifts/$shift/close", cashier.auth, mapOf("counts" to emptyList<Any>()))
                .expect(200)

            reportCapture(stay, receipt, cashier, "300.00").expect(200)["outcome"].asString() shouldBe "RECORDED"
            org.awaitility.Awaitility
                .await()
                .atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until { receiptStatus(receipt) == "UNALLOCATED" }

            val problem = settle(stay, cashier()).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")

            problem["receiptRequestIds"].values().map { it.asString() } shouldBe listOf(receipt.toString())
        }

    @Test
    @Suppress("LongMethod") // a política do late, a segunda conta, a regra e as duas contas do acerto
    fun `with the room charge routed to another folio the late goes there and the capture covers only its folio`() {
        val original = frontdesk.policy()
        try {
            frontdesk.putPolicy(original + mapOf("lateCheckOut" to mapOf("limitTime" to "18:00", "fee" to "80.00")))
            with(billing) {
                val cashier = cashier()
                val stay = checkedInWithDeposit(tef())
                approveTef(stay)
                val other = openFolio("RESERVATION", stay.id)
                createRule(stay.folio, other, today(), codes = listOf(codeId("ROOM_CHARGE"))).expect(201)
                post(stay.folio, codeId("MISCELLANEOUS"), "300.00")

                val settled =
                    call(
                        POST,
                        "/api/v1/reservations/${stay.id}/deposit-settlement",
                        cashier.auth,
                        mapOf("lateCheckOutFee" to "80.00"),
                    ).expect(200)

                val late = settled.uuid("latePostingId")
                postings(other).map { it["id"].asString() }.contains(late.toString()) shouldBe true
                val folios = settled["folios"].values().associateBy { it["folioId"].asString() }
                val own = folios.getValue(stay.folio.toString())
                own["balance"].asString() shouldBe "300.00"
                own["captures"].values().single()["amount"].asString() shouldBe "300.00"
                own["remaining"].asString() shouldBe "0.00"
                val target = folios.getValue(other.toString())
                target["balance"].asString() shouldBe "480.00"
                target["captures"].values().toList() shouldBe emptyList()
                target["remaining"].asString() shouldBe "480.00"
            }
        } finally {
            frontdesk.putPolicy(original)
        }
    }

    @Test
    fun `a PENDING deposit is DEPOSIT_SETTLEMENT_IN_PROGRESS with the deposit and nothing is posted`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef(), departure = today())

            val problem = settle(stay, cashier).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")

            problem["cardAuthorizationRequestIds"].values().map { it.asString() } shouldBe
                listOf(stay.deposit.toString())
            postings(stay.folio) shouldBe emptyList()
        }

    @Test
    fun `without an open shift and an AUTHORIZED deposit it is CASHIER_SHIFT_REQUIRED and nothing is posted`(): Unit =
        with(billing) {
            val noShift = operator(shift = false)
            val stay = checkedInWithDeposit(tef(), departure = today())
            approveTef(stay)

            settle(stay, noShift).problem(422, "CASHIER_SHIFT_REQUIRED")

            postings(stay.folio) shouldBe emptyList()
        }

    @Test
    fun `without the check-out or the payments receive permission it is 403`(): Unit =
        with(billing) {
            val stay = checkedInWithDeposit(tef())
            val onlyCheckOut = ReservationsTestSupport.Operator(iam.createUserWith(frontdesk.grant(CHECK_OUT)))
            val onlyReceive = ReservationsTestSupport.Operator(iam.createUserWith(billingGrant(RECEIVE)))

            settle(stay, onlyCheckOut).problem(403, "PERMISSION_DENIED")
            settle(stay, onlyReceive).problem(403, "PERMISSION_DENIED")
        }

    @Test
    fun `a reservation not in house is RESERVATION_TRANSITION_NOT_ALLOWED`(): Unit =
        with(billing) {
            val stay = frontdesk.stay()
            val booked = stay.book(frontdesk.guest())

            call(POST, "/api/v1/reservations/${booked.id}/deposit-settlement", admin)
                .problem(409, "RESERVATION_TRANSITION_NOT_ALLOWED")
        }

    @Test
    fun `in a day use the arrival night charge posted by the settlement is not posted again by the check-out`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef(), departure = today())
            approveTef(stay)

            val settled = settle(stay, cashier).expect(200)

            settled["postedChargeIds"].values().toList().size shouldBe 1
            val capture = settled["folios"][0]["captures"].values().single()
            capture["amount"].asString() shouldBe "400.00"
            reportCapture(stay, capture.uuid("receiptRequestId"), cashier, "400.00").expect(200)
            awaitBalance(stay.folio, "0.00")
            checkOut(stay, cashier).expect(200)
            postings(stay.folio).size shouldBe 1
        }

    @Test
    fun `a card receipt still pending on the folio holds the settlement and nothing is captured`(): Unit =
        with(billing) {
            val cashier = cashier()
            val stay = checkedInWithDeposit(tef())
            approveTef(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            orderCreated()
            val pending =
                call(
                    POST,
                    "/api/v1/folios/${stay.folio}/receipt-requests",
                    cashier.auth,
                    mapOf(
                        "method" to "CREDIT_CARD",
                        "amount" to "300.00",
                        "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"),
                    ),
                ).expect(CREATED).uuid("id")

            val problem = settle(stay, cashier).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")

            problem["receiptRequestIds"].values().map { it.asString() } shouldBe listOf(pending.toString())
            captureReceipts(stay.folio) shouldBe 1L
            val read = readDeposit(stay)
            read["status"].asString() shouldBe "AUTHORIZED"
            read["capturedAmount"].asString() shouldBe "0.00"
        }

    // --- Smart POS ------------------------------------------------------------------------------------------------

    @Test
    fun `with the provider down the Smart POS capture is 200 and stays pending to send`(): Unit =
        with(billing) {
            val cashier = cashier()
            orderCreated()
            val stay = checkedInWithDeposit(smartPos())
            approveSmartPos(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            FakePspTestServer.server.stubFor(
                post(urlEqualTo("${TerminalOperationTestSupport.ORDERS}/$ORDER_ID/capture"))
                    .willReturn(aResponse().withStatus(UNAVAILABLE)),
            )

            val response = settle(stay, cashier)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            val capture = response.expect(200)["folios"][0]["captures"].values().single()
            capture["mode"].asString() shouldBe "SMART_POS"
            capture["amount"].asString() shouldBe "300.00"
            settle(stay, cashier).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
        }

    @Test
    fun `a Smart POS deposit with a zero balance is released by the server after the transaction`(): Unit =
        with(billing) {
            val cashier = cashier()
            orderCreated()
            val stay = checkedInWithDeposit(smartPos())
            approveSmartPos(stay)
            prepayArrivalNight(stay, cashier)
            terminal.stubCancel(ORDER_ID, UNAVAILABLE)

            val response = settle(stay, cashier)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 200 }
            val release = response.expect(200)["folios"][0]["releases"].values().single()
            release["action"].asString() shouldBe "SERVER_RELEASE"
            release["mode"].asString() shouldBe "SMART_POS"
            readDeposit(stay)["releaseStatus"].isNull shouldBe false
            terminal.cancels(ORDER_ID) shouldBe 1
        }

    @Test
    @Suppress("LongMethod") // o fluxo inteiro: caução, acerto, envio, verificação e check-out
    fun `a Smart POS capture sent after the transaction is confirmed by verification and the check-out closes`(): Unit =
        with(billing) {
            val cashier = cashier()
            orderCreated()
            val stay = checkedInWithDeposit(smartPos())
            val authorized = approveSmartPos(stay)
            prepayArrivalNight(stay, cashier)
            post(stay.folio, codeId("MISCELLANEOUS"), "300.00")
            smartPosCapture.stubCapture(authorized, 200, smartPosCapture.capturedOrder(authorized))

            val capture = settle(stay, cashier).expect(200)["folios"][0]["captures"].values().single()

            capture["mode"].asString() shouldBe "SMART_POS"
            capture["amount"].asString() shouldBe "300.00"
            smartPosCapture.captures(authorized) shouldBe 1
            terminal.stubOrder(ORDER_ID, smartPosCapture.capturedOrder(authorized))
            checks.check(authorized.id)
            awaitBalance(stay.folio, "0.00")
            val read = readDeposit(stay)
            read["status"].asString() shouldBe "CAPTURED"
            read["capturedAmount"].asString() shouldBe "300.00"
            read["releasedAmount"].asString() shouldBe "200.00"
            val checkedOut = checkOut(stay, cashier)
            withClue(checkedOut.getContentAsString(Charsets.UTF_8)) { checkedOut.status shouldBe 200 }
            folio(stay.folio)["status"].asString() shouldBe "CLOSED"
        }

    @Test
    fun `a Smart POS release from the settlement is RELEASED by the verification and the check-out closes`(): Unit =
        with(billing) {
            val cashier = cashier()
            orderCreated()
            val stay = checkedInWithDeposit(smartPos())
            val authorized = approveSmartPos(stay)
            prepayArrivalNight(stay, cashier)
            val canceled = order(authorized.reference, "canceled", ORDER_ID, amount = "500.00")
            terminal.stubCancel(ORDER_ID, 200, canceled)

            val release = settle(stay, cashier).expect(200)["folios"][0]["releases"].values().single()

            release["action"].asString() shouldBe "SERVER_RELEASE"
            terminal.cancels(ORDER_ID) shouldBe 1
            settle(stay, cashier).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")
            terminal.stubOrder(ORDER_ID, canceled)
            checks.check(authorized.id)
            readDeposit(stay)["status"].asString() shouldBe "RELEASED"
            val checkedOut = checkOut(stay, cashier)
            withClue(checkedOut.getContentAsString(Charsets.UTF_8)) { checkedOut.status shouldBe 200 }
            folio(stay.folio)["status"].asString() shouldBe "CLOSED"
        }

    // --- Apoio ----------------------------------------------------------------------------------------------------

    private data class Stay(
        val id: UUID,
        val folio: UUID,
        val deposit: UUID,
    )

    private fun today(): LocalDate = hotelApi.currentBusinessDate()

    private fun tef(): Map<String, Any?> = mapOf("mode" to "TEF")

    private fun smartPos(): Map<String, Any?> = mapOf("mode" to "SMART_POS", "terminal" to "POS-1")

    /** Uma reserva hospedada com a caução integrada de 500,00 pedida no check-in (D1). */
    private fun checkedInWithDeposit(
        card: Map<String, Any?>,
        departure: LocalDate = today().plusDays(2),
    ): Stay =
        with(billing) {
            val stay = frontdesk.stay()
            val holder = frontdesk.guest()
            val booked = stay.book(holder, departure)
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
                    "deposit" to mapOf("method" to "CARD", "amount" to "500.00", "card" to card),
                )
            val response = call(POST, "/api/v1/reservations/${booked.id}/check-in", admin, body).expect(200)
            Stay(booked.id, booked.folio, response["deposit"].uuid("cardAuthorizationRequestId"))
        }

    /**
     * Recebe antes, em dinheiro, a diária da noite da chegada (400,00) que o acerto lança na saída do dia da chegada
     * (H14): assim o saldo do acerto é só o que o teste lança.
     */
    private fun prepayArrivalNight(
        stay: Stay,
        cashier: ReservationsTestSupport.Operator,
    ) {
        frontdesk.pay(stay.folio, cashier, ARRIVAL_NIGHT)
    }

    private fun authorizationOf(stay: Stay): CardAuthorizationId =
        CardAuthorizationId(
            jdbc
                .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
                .param("id", stay.deposit)
                .query(UUID::class.java)
                .single(),
        )

    /** O terminal TEF aprova a caução (o `card-result` da E04). */
    private fun approveTef(stay: Stay) =
        with(billing) {
            call(
                POST,
                "/api/v1/folios/${stay.folio}/card-authorization-requests/${stay.deposit}/card-result",
                admin,
                cardReport("P${suffix()}", "500.00"),
            ).expect(200)["outcome"].asString() shouldBe "RECORDED"
        }

    /** A verificação pela consulta aprova a caução Smart POS. */
    private fun approveSmartPos(stay: Stay): CardCaptureSmartPosTestSupport.Authorized {
        val authorization = authorizationOf(stay)
        val authorized =
            CardCaptureSmartPosTestSupport.Authorized(
                authorization,
                ORDER_ID,
                terminal.reference(authorization),
                newPaymentId(),
            )
        terminal.stubOrder(
            ORDER_ID,
            authorizedOrder(
                authorized.reference,
                ORDER_ID,
                amount = "500.00",
                payment = authorizedPayment(authorized.paymentId, amount = "500.00"),
            ),
        )
        checks.check(authorization) shouldBe TerminalCheckOutcome.Confirmed
        return authorized
    }

    private fun cardReport(
        nsu: String,
        amount: String,
    ): Map<String, Any?> =
        mapOf(
            "terminalId" to "T-01",
            "acquirer" to "STONE",
            "nsu" to nsu,
            "authorizationCode" to "CAP123",
            "brand" to "VISA",
            "last4" to "1234",
            "amount" to amount,
            "approved" to true,
        )

    private fun reportCapture(
        stay: Stay,
        receipt: UUID,
        operator: ReservationsTestSupport.Operator,
        amount: String,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/${stay.folio}/receipt-requests/$receipt/card-result",
            operator.auth,
            cardReport("C${suffix()}", amount),
        )

    private fun readDeposit(stay: Stay): JsonNode =
        with(billing) {
            call(GET, "/api/v1/folios/${stay.folio}/card-authorization-requests/${stay.deposit}", admin).expect(200)
        }

    private fun settle(
        stay: Stay,
        operator: ReservationsTestSupport.Operator,
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/reservations/${stay.id}/deposit-settlement", operator.auth)

    private fun checkOut(
        stay: Stay,
        operator: ReservationsTestSupport.Operator,
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/reservations/${stay.id}/check-out", operator.auth)

    /** O pagamento da captura nasce pelo `PaymentSucceededListener`, assíncrono: espera o saldo [expected]. */
    private fun awaitBalance(
        folio: UUID,
        expected: String,
    ) {
        org.awaitility.Awaitility
            .await()
            .atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .until { billing.balance(folio) == expected }
    }

    private fun receiptStatus(receipt: UUID): String =
        jdbc
            .sql("SELECT status FROM billing.receipt_request WHERE id = :id")
            .param("id", receipt)
            .query(String::class.java)
            .single()

    /** Os reportes do terminal gravados para a pré-autorização [id] (o da aprovação; nenhum de liberação). */
    private fun terminalReports(id: CardAuthorizationId): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.card_authorization_report WHERE authorization_id = :id")
            .param("id", id.value)
            .query(Long::class.java)
            .single()

    private fun captureReceipts(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id AND method = 'CREDIT_CARD'")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    /** Recepcionista do check-out com o recebimento, a leitura das contas e o caixa (com o turno aberto). */
    private fun operator(shift: Boolean): ReservationsTestSupport.Operator {
        val operator =
            ReservationsTestSupport.Operator(
                iam.createUserWith(
                    frontdesk.grant(CHECK_OUT),
                    billingGrant(RECEIVE),
                    billingGrant(BillingPermissions.FOLIOS_READ),
                    billingGrant(BillingPermissions.CASHIER_OPERATE),
                ),
            )
        if (shift) billing.openShift(operator.auth)
        return operator
    }

    private fun cashier() = operator(shift = true)

    private fun billingGrant(code: PermissionCode) = TestGrant(BillingTestSupport.definition(code), ALL)

    /** Um sufixo único de 12 caracteres hexadecimais (no máximo 12 dígitos, como o NSU aceita). */
    private fun suffix(): String =
        UuidV7
            .generate()
            .toString()
            .replace("-", "")
            .takeLast(SUFFIX)
            .uppercase()

    /** A order Smart POS da caução criada pelo `FAKE_PSP`. */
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

    /** Roda as [calls] em requisições simultâneas e devolve as respostas, na mesma ordem. */
    private fun concurrently(vararg calls: () -> MockHttpServletResponse): List<MockHttpServletResponse> {
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(calls.size)
        try {
            return calls
                .map { call ->
                    pool.submit(
                        Callable {
                            start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
                            call()
                        },
                    )
                }.also { start.countDown() }
                .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        val CHECK_OUT = FrontdeskPermissions.STAYS_CHECK_OUT
        val RECEIVE = BillingPermissions.PAYMENTS_RECEIVE
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val CREATED = 201
        const val UNAVAILABLE = 503
        const val TIMEOUT_SECONDS = 30L
        const val SUFFIX = 12
        const val ARRIVAL_NIGHT = "400.00"
    }
}
