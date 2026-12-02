package com.zeny.hotel.frontdesk

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * A caução integrada no check-in (D1 da M7 E27): o cartão TEF ou Smart POS e o Pix pedidos na conta da reserva, na
 * transação do check-in, com o envio ao provedor depois dela (o provedor fora do ar não vira `500`); o Pix sem turno
 * desfaz o check-in inteiro; as recusas de formato com o campo em `deposit.…`, a permissão do `billing` exigida antes
 * de qualquer escrita e o número de cartão recusado sem eco.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, InventoryTestConfiguration::class)
@TestPropertySource(
    properties = [
        CARD_PROVIDER_FAKE_PSP,
        SMART_POS_TERMINALS,
        FAKE_PSP_SHORT_READ_TIMEOUT,
        "zeny.payments.pix-provider=FAKE_PSP",
    ],
)
@Suppress("TooManyFunctions") // um cenário por critério da caução no check-in
class FrontdeskCheckInDepositApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired hotelApi: HotelApi,
    @Autowired roomsApi: RoomsApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val frontdesk = FrontdeskTestSupport(iam, support, hotelApi, roomsApi, jsonMapper)
    private val billing = support.billing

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

    // --- Cartão ---------------------------------------------------------------------------------------------------

    @Test
    fun `a TEF deposit is requested on the reservation folio and read PENDING from billing`(): Unit =
        with(billing) {
            val booked = booked()

            val response = checkIn(booked, deposit(card = mapOf("mode" to "TEF"))).expect(200)

            response["reservation"]["status"].asString() shouldBe "IN_HOUSE"
            val deposit = response["deposit"]
            deposit["method"].asString() shouldBe "CARD"
            deposit["folioId"].asString() shouldBe booked.folio.toString()
            deposit["receiptRequestId"].isNull shouldBe true
            val id = deposit.uuid("cardAuthorizationRequestId")
            val read =
                call(GET, "/api/v1/folios/${booked.folio}/card-authorization-requests/$id", admin).expect(200)
            read["status"].asString() shouldBe "PENDING"
            read["mode"].asString() shouldBe "TEF"
            read["amount"].asString() shouldBe "500.00"
            read["folioId"].asString() shouldBe booked.folio.toString()
            val after =
                support
                    .auditEntries(booked.id)
                    .single { it["action"] == "frontdesk.stay.check-in" }["after"]
                    .toString()
            withClue(after) {
                after.contains("\"depositMethod\": \"CARD\"") shouldBe true
                after.contains("\"depositCardAuthorizationRequestId\": \"$id\"") shouldBe true
            }
        }

    @Test
    fun `a Smart POS deposit sends the order after the check-in transaction`(): Unit =
        with(billing) {
            val booked = booked()
            orderCreated(CREATED)

            val response = checkIn(booked, deposit(card = smartPos())).expect(200)

            val id = response["deposit"].uuid("cardAuthorizationRequestId")
            val read =
                call(GET, "/api/v1/folios/${booked.folio}/card-authorization-requests/$id", admin).expect(200)
            read["mode"].asString() shouldBe "SMART_POS"
            read["requestStatus"].asString() shouldBe "SENT"
        }

    @Test
    fun `with the provider down a Smart POS deposit still checks in, with the sending PENDING and never 500`(): Unit =
        with(billing) {
            val booked = booked()
            orderCreated(UNAVAILABLE)

            val raw = checkIn(booked, deposit(card = smartPos()))

            withClue(raw.raw.getContentAsString(Charsets.UTF_8)) { raw.raw.status shouldBe 200 }
            val id = raw.expect(200)["deposit"].uuid("cardAuthorizationRequestId")
            call(GET, "/api/v1/folios/${booked.folio}/card-authorization-requests/$id", admin)
                .expect(200)["requestStatus"]
                .asString() shouldBe "PENDING"
            support.status(booked.id) shouldBe "IN_HOUSE"
        }

    // --- Pix ------------------------------------------------------------------------------------------------------

    @Test
    fun `a Pix deposit with an open shift creates the receipt request and sends the charge afterwards`(): Unit =
        with(billing) {
            stubCreateAnyCharge()
            val booked = booked()
            val cashier = operator(cashier = true)
            openShift(cashier.auth)

            val response = checkIn(booked, pix(), cashier.auth).expect(200)

            val deposit = response["deposit"]
            deposit["method"].asString() shouldBe "PIX"
            deposit["folioId"].asString() shouldBe booked.folio.toString()
            deposit["cardAuthorizationRequestId"].isNull shouldBe true
            val id = deposit.uuid("receiptRequestId")
            val read = call(GET, "/api/v1/folios/${booked.folio}/receipt-requests/$id", admin).expect(200)
            read["method"].asString() shouldBe "PIX"
            read["amount"].asString() shouldBe "300.00"
            read["deposit"].asBoolean() shouldBe false
            read["status"].asString() shouldBe "AWAITING_PAYMENT"
            read["pix"]["requestStatus"].asString() shouldBe "SENT"
        }

    @Test
    fun `a Pix deposit without an open shift is CASHIER_SHIFT_REQUIRED and the check-in is undone`() {
        val booked = booked()
        val receptionist = operator(cashier = false)

        checkIn(booked, pix(), receptionist.auth).problem(422, "CASHIER_SHIFT_REQUIRED")

        support.status(booked.id) shouldBe "CONFIRMED"
        receiptRequests(booked.folio) shouldBe 0
    }

    // --- Recusas de formato ---------------------------------------------------------------------------------------

    @Test
    fun `an expiry above 60 minutes is refused on deposit expiresInMinutes`() {
        val booked = booked()

        fieldsOf(checkIn(booked, deposit(card = mapOf("mode" to "TEF"), expiresInMinutes = 61))) shouldBe
            listOf("deposit.expiresInMinutes")
        support.status(booked.id) shouldBe "CONFIRMED"
    }

    @Test
    fun `a deposit with the manual preAuthorization is VALIDATION_FAILED on deposit`() {
        val booked = booked()
        val body = body(booked, deposit(card = mapOf("mode" to "TEF"))) + ("preAuthorization" to manualHold())

        val problem = frontdesk.Response(call(booked, body)).problem(400, "VALIDATION_FAILED")

        problem["errors"].values().map { it["field"].asString() } shouldBe listOf("deposit")
        support.status(booked.id) shouldBe "CONFIRMED"
    }

    @Test
    fun `the terminal is refused in TEF and required in Smart POS, and card is refused in Pix`() {
        val booked = booked()

        val tef = deposit(card = mapOf("mode" to "TEF", "terminal" to "POS-1"))
        fieldsOf(checkIn(booked, tef)) shouldBe listOf("deposit.card.terminal")
        val smartPos = deposit(card = mapOf("mode" to "SMART_POS"))
        fieldsOf(checkIn(booked, smartPos)) shouldBe listOf("deposit.card.terminal")
        val pixWithCard = pix() + ("card" to mapOf("mode" to "TEF"))
        fieldsOf(checkIn(booked, pixWithCard)) shouldBe listOf("deposit.card")
        support.status(booked.id) shouldBe "CONFIRMED"
    }

    @Test
    fun `an unknown terminal alias is CARD_TERMINAL_UNKNOWN on deposit card terminal with nothing written`() {
        val booked = booked()

        val problem =
            checkIn(booked, deposit(card = mapOf("mode" to "SMART_POS", "terminal" to "POS-9")))
                .problem(400, "CARD_TERMINAL_UNKNOWN")

        problem["errors"].values().map { it["field"].asString() } shouldBe listOf("deposit.card.terminal")
        support.status(booked.id) shouldBe "CONFIRMED"
        cardRequests(booked.folio) shouldBe 0
    }

    @Test
    fun `a terminal that looks like a card number is CARD_NUMBER_NOT_ACCEPTED without echoing it`() {
        val booked = booked()

        val raw = checkIn(booked, deposit(card = mapOf("mode" to "SMART_POS", "terminal" to PAN)))

        raw.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
        raw.raw.getContentAsString(Charsets.UTF_8) shouldNotContain PAN
        support.status(booked.id) shouldBe "CONFIRMED"
    }

    // --- Permissão ------------------------------------------------------------------------------------------------

    @Test
    fun `without billing payments receive a deposit is 403 and nothing is written`() {
        val booked = booked()
        val onlyCheckIn = ReservationsTestSupport.Operator(iam.createUserWith(frontdesk.grant(CHECK_IN)))

        checkIn(booked, deposit(card = mapOf("mode" to "TEF")), onlyCheckIn.auth).problem(403, "PERMISSION_DENIED")

        support.status(booked.id) shouldBe "CONFIRMED"
        cardRequests(booked.folio) shouldBe 0
        // Sem caução, a mesma recepcionista faz o check-in.
        checkIn(booked, null, onlyCheckIn.auth).expect(200)
    }

    // --- Apoio ----------------------------------------------------------------------------------------------------

    /** Uma reserva confirmada de hoje, com a UH alocada e pronta, e o hóspede principal dela. */
    private fun booked(): Booked {
        val stay = frontdesk.stay()
        val holder = frontdesk.guest()
        val booked = stay.book(holder)
        stay.ready()
        return Booked(booked.id, booked.folio, holder)
    }

    private data class Booked(
        val id: UUID,
        val folio: UUID,
        val holder: UUID,
    )

    private fun deposit(
        card: Map<String, Any?>?,
        amount: String = "500.00",
        expiresInMinutes: Int? = null,
    ): Map<String, Any?> =
        mapOf("method" to "CARD", "amount" to amount, "card" to card, "expiresInMinutes" to expiresInMinutes)

    private fun pix(): Map<String, Any?> = mapOf("method" to "PIX", "amount" to "300.00")

    private fun smartPos() = mapOf("mode" to "SMART_POS", "terminal" to "POS-1")

    private fun manualHold(): Map<String, Any?> = frontdesk.preAuthorization()

    private fun body(
        booked: Booked,
        deposit: Map<String, Any?>?,
    ): Map<String, Any?> =
        mapOf(
            "guests" to
                listOf(
                    mapOf(
                        "guestId" to booked.holder,
                        "primary" to true,
                        "travelReason" to "LAZER",
                        "transportMode" to "AUTOMOVEL",
                    ),
                ),
            "deposit" to deposit,
        )

    private fun call(
        booked: Booked,
        body: Map<String, Any?>,
        auth: RequestPostProcessor = iam.asAdmin(),
    ) = billing.call(POST, "/api/v1/reservations/${booked.id}/check-in", auth, body)

    private fun checkIn(
        booked: Booked,
        deposit: Map<String, Any?>?,
        auth: RequestPostProcessor = iam.asAdmin(),
    ) = frontdesk.Response(call(booked, body(booked, deposit), auth))

    /** Os campos da recusa de formato (`400 VALIDATION_FAILED`). */
    private fun fieldsOf(response: FrontdeskTestSupport.Response): List<String> =
        response.problem(400, "VALIDATION_FAILED")["errors"].values().map { it["field"].asString() }

    /** Uma recepcionista com o check-in e o recebimento; com [cashier], também opera o caixa e lê as contas. */
    private fun operator(cashier: Boolean): ReservationsTestSupport.Operator {
        val grants =
            listOf(frontdesk.grant(CHECK_IN), billingGrant(BillingPermissions.PAYMENTS_RECEIVE)) +
                if (cashier) {
                    listOf(
                        billingGrant(BillingPermissions.CASHIER_OPERATE),
                        billingGrant(BillingPermissions.FOLIOS_READ),
                    )
                } else {
                    emptyList()
                }
        return ReservationsTestSupport.Operator(iam.createUserWith(*grants.toTypedArray()))
    }

    private fun billingGrant(code: PermissionCode) = TestGrant(BillingTestSupport.definition(code), ALL)

    private fun cardRequests(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.card_authorization_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun receiptRequests(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    /** A order Smart POS criada pelo `FAKE_PSP` com o [status] HTTP (503: o provedor fora do ar). */
    private fun orderCreated(status: Int) {
        val body =
            """{"id":"$ORDER_ID","type":"point","status":"created","capture_mode":"manual",""" +
                """"external_reference":"{{jsonPath request.body '$.external_reference'}}",""" +
                """"total_amount":"{{jsonPath request.body '$.transactions.payments[0].amount'}}",""" +
                """"config":{"point":{"terminal_id":"{{jsonPath request.body '$.config.point.terminal_id'}}"}},""" +
                """"transactions":{"payments":[]}}"""
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(TerminalOperationTestSupport.ORDERS)).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
    }

    /** Uma cobrança que o `FAKE_PSP` aceita para qualquer `txid`. */
    private fun stubCreateAnyCharge() {
        FakePspTestServer.server.stubFor(
            put(urlPathMatching("${FakePspTestServer.BASE_PATH}/cob/.+"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .willReturn(
                    aResponse()
                        .withStatus(CREATED)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody(FakePspTestServer.charge(TXID_TEMPLATE, "ATIVA", "300.00")),
                ),
        )
    }

    private companion object {
        val CHECK_IN = FrontdeskPermissions.STAYS_CHECK_IN
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val CREATED = 201
        const val UNAVAILABLE = 503
        const val TXID_TEMPLATE = "{{request.pathSegments.[3]}}"
        const val PAN = "4111111111111111"
    }
}
