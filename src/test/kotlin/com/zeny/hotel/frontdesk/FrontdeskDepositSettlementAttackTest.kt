package com.zeny.hotel.frontdesk

import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.shared.PermissionCode
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataques do testador à M7 E27 (acerto da caução e caução integrada no check-in): o late do acerto repetido com outro
 * valor e concorrente (D4), a recusa de permissão sem nada gravado (Riscos: autorização), a trilha
 * `billing.folio.deposit-settlement` sem dado de cartão (RNF-11, PCI) e os limites do valor da caução
 * (`deposit.amount`).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, InventoryTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS])
@Suppress("TooManyFunctions", "LongParameterList") // um ataque por risco; os beans do fluxo
class FrontdeskDepositSettlementAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotelApi: HotelApi,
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

    // --- Late do acerto (D4) --------------------------------------------------------------------------------------

    @Test
    fun `a second settlement with another late is LATE_CHECK_OUT_ALREADY_POSTED and posts nothing`() =
        withLatePolicy("50.00") { original ->
            val booked = frontdesk.stay().checkedIn()
            frontdesk.Response(settle(booked.id, admin(), late("50.00"))).expect(200)
            frontdesk.putPolicy(original + lateFee("60.00"))

            val problem =
                frontdesk
                    .Response(settle(booked.id, admin(), late("60.00")))
                    .problem(409, "LATE_CHECK_OUT_ALREADY_POSTED")

            problem["postedFee"].asString() shouldBe "50.00"
            lates(booked.folio) shouldBe listOf("50.00")
            support.status(booked.id) shouldBe "IN_HOUSE"
        }

    @Test
    fun `a settlement repeated with the same late returns the same posting and posts it once`() =
        withLatePolicy("50.00") {
            val booked = frontdesk.stay().checkedIn()
            val first = latePostingId(settle(booked.id, admin(), late("50.00")))

            val second = latePostingId(settle(booked.id, admin(), late("50.00")))

            second shouldBe first
            lates(booked.folio) shouldBe listOf("50.00")
        }

    @Test
    fun `two simultaneous settlements with the same late post it once and neither fails`() =
        withLatePolicy("50.00") {
            val booked = frontdesk.stay().checkedIn()

            val responses =
                concurrently(
                    { settle(booked.id, admin(), late("50.00")) },
                    { settle(booked.id, admin(), late("50.00")) },
                )

            withClue(responses.map { response -> response.getContentAsString(Charsets.UTF_8) }) {
                responses.map { response -> response.status } shouldBe listOf(200, 200)
            }
            lates(booked.folio) shouldBe listOf("50.00")
        }

    @Test
    fun `a zero or negative late fee in the settlement is refused on lateCheckOutFee and posts nothing`() =
        withLatePolicy("50.00") { _ ->
            val booked = frontdesk.stay().checkedIn()
            val before = support.postings(booked.folio).size

            listOf("0.00", "-50.00").forEach { fee ->
                withClue(fee) {
                    frontdesk
                        .Response(settle(booked.id, admin(), late(fee)))
                        .problem(400, "VALIDATION_FAILED")["errors"]
                        .values()
                        .map { it["field"].asString() } shouldBe listOf("lateCheckOutFee")
                }
            }

            support.postings(booked.folio) shouldHaveSize before
        }

    // --- Autorização ----------------------------------------------------------------------------------------------

    @Test
    fun `a settlement without either permission writes nothing even with a late`() =
        withLatePolicy("50.00") {
            val booked = frontdesk.stay().checkedIn()
            val before = support.postings(booked.folio).size
            val onlyCheckOut = ReservationsTestSupport.Operator(iam.createUserWith(frontdesk.grant(CHECK_OUT)))
            val onlyReceive = ReservationsTestSupport.Operator(iam.createUserWith(billingGrant(RECEIVE)))

            frontdesk
                .Response(settle(booked.id, onlyCheckOut.auth, late("50.00")))
                .problem(403, "PERMISSION_DENIED")
            frontdesk
                .Response(settle(booked.id, onlyReceive.auth, late("50.00")))
                .problem(403, "PERMISSION_DENIED")

            support.postings(booked.folio) shouldHaveSize before
            lates(booked.folio) shouldBe emptyList()
            settlementAudits(booked.folio) shouldBe 0L
        }

    // --- Trilha do acerto (RNF-11, PCI) ---------------------------------------------------------------------------

    @Test
    fun `the settlement trail keeps only ids and balance, no card data, and a refused retry adds none`(): Unit =
        with(billing) {
            val cashier = cashier()
            val (booked, deposit) = checkedInWithTefDeposit()
            call(
                POST,
                "/api/v1/folios/${booked.folio}/card-authorization-requests/$deposit/card-result",
                admin,
                cardReport(),
            ).expect(200)["outcome"].asString() shouldBe "RECORDED"
            frontdesk.pay(booked.folio, cashier, ARRIVAL_NIGHT)
            post(booked.folio, codeId("MISCELLANEOUS"), "300.00")

            val capture =
                settle(booked.id, cashier.auth, null).expect(200)["folios"][0]["captures"][0]
            frontdesk.Response(settle(booked.id, cashier.auth, null)).problem(409, "DEPOSIT_SETTLEMENT_IN_PROGRESS")

            val trail = settlementTrail(booked.folio)
            trail shouldHaveSize 1
            val after = trail.single()
            after shouldContain capture["receiptRequestId"].asString()
            after shouldContain deposit.toString()
            after shouldContain "300.00"
            listOf(NSU, AUTHORIZATION_CODE, LAST4, "VISA", "STONE", "T-01").forEach { secret ->
                withClue(secret) { after shouldNotContain secret }
            }
        }

    // --- Parsing do deposit ---------------------------------------------------------------------------------------

    @Test
    fun `a deposit amount of zero, negative or above one million is refused on deposit amount with nothing written`() {
        listOf("0.00", "-5.00", "1000000.01").forEach { amount ->
            withClue(amount) {
                val stay = frontdesk.stay()
                val holder = frontdesk.guest()
                val booked = stay.book(holder, today().plusDays(2))
                stay.ready()
                val body = checkInBody(holder, mapOf("method" to "CARD", "amount" to amount, "card" to TEF))

                val problem = with(billing) { checkIn(booked.id, body).expect(400) }

                problem["errors"].values().map { it["field"].asString() } shouldBe listOf("deposit.amount")
                support.status(booked.id) shouldBe "CONFIRMED"
                cardRequests(booked.folio) shouldBe 0L
            }
        }
    }

    @Test
    fun `a deposit method outside CARD and PIX is a 400 and the check-in is not done`() {
        val stay = frontdesk.stay()
        val holder = frontdesk.guest()
        val booked = stay.book(holder, today().plusDays(2))
        stay.ready()
        val body = checkInBody(holder, mapOf("method" to "CASH", "amount" to "100.00"))

        val response = checkIn(booked.id, body)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 400 }
        support.status(booked.id) shouldBe "CONFIRMED"
        cardRequests(booked.folio) shouldBe 0L
    }

    // --- Apoio ----------------------------------------------------------------------------------------------------

    private fun today(): LocalDate = hotelApi.currentBusinessDate()

    private fun admin(): RequestPostProcessor = iam.asAdmin()

    private fun late(fee: String): Map<String, Any?> = mapOf("lateCheckOutFee" to fee)

    private fun latePostingId(response: MockHttpServletResponse): String =
        frontdesk.Response(response).expect(200)["latePostingId"].asString()

    private fun lateFee(fee: String): Map<String, Any?> =
        mapOf("lateCheckOut" to mapOf("limitTime" to "18:00", "fee" to fee))

    private fun withLatePolicy(
        fee: String,
        block: (Map<String, Any?>) -> Unit,
    ) {
        val original = frontdesk.policy()
        try {
            frontdesk.putPolicy(original + lateFee(fee))
            block(original)
        } finally {
            frontdesk.putPolicy(original)
        }
    }

    private fun settle(
        id: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?>?,
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/reservations/$id/deposit-settlement", auth, body, UuidV7.generate().toString())

    private fun checkIn(
        id: UUID,
        body: Map<String, Any?>,
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/reservations/$id/check-in", admin(), body)

    private fun checkInBody(
        holder: UUID,
        deposit: Map<String, Any?>,
    ): Map<String, Any?> =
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
            "deposit" to deposit,
        )

    private fun checkedInWithTefDeposit(): Pair<FrontdeskTestSupport.Booked, UUID> {
        val stay = frontdesk.stay()
        val holder = frontdesk.guest()
        val booked = stay.book(holder, today().plusDays(2))
        stay.ready()
        val body = checkInBody(holder, mapOf("method" to "CARD", "amount" to "500.00", "card" to TEF))
        return with(billing) {
            booked to checkIn(booked.id, body).expect(200)["deposit"].uuid("cardAuthorizationRequestId")
        }
    }

    private fun cardReport(): Map<String, Any?> =
        mapOf(
            "terminalId" to "T-01",
            "acquirer" to "STONE",
            "nsu" to NSU,
            "authorizationCode" to AUTHORIZATION_CODE,
            "brand" to "VISA",
            "last4" to LAST4,
            "amount" to "500.00",
            "approved" to true,
        )

    /** Os valores do late check-out lançados na conta (estornos à parte). */
    private fun lates(folio: UUID): List<Any?> =
        support.postings(folio).filter { it["description"] == LATE }.map { it["amount"] }

    private fun cardRequests(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.card_authorization_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun settlementTrail(folio: UUID): List<String> =
        jdbc
            .sql("SELECT after_state::text FROM audit.audit_entry WHERE action = :action AND entity_id = :id")
            .param("action", SETTLEMENT_ACTION)
            .param("id", folio.toString())
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun settlementAudits(folio: UUID): Long = settlementTrail(folio).size.toLong()

    private fun cashier(): ReservationsTestSupport.Operator {
        val operator =
            ReservationsTestSupport.Operator(
                iam.createUserWith(
                    frontdesk.grant(CHECK_OUT),
                    billingGrant(RECEIVE),
                    billingGrant(BillingPermissions.FOLIOS_READ),
                    billingGrant(BillingPermissions.CASHIER_OPERATE),
                ),
            )
        billing.openShift(operator.auth)
        return operator
    }

    private fun billingGrant(code: PermissionCode) = TestGrant(BillingTestSupport.definition(code), ALL)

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
        val TEF = mapOf("mode" to "TEF")
        const val LATE = "Late check-out"
        const val SETTLEMENT_ACTION = "billing.folio.deposit-settlement"
        const val ARRIVAL_NIGHT = "400.00"
        const val NSU = "987654321012"
        const val AUTHORIZATION_CODE = "AUT777"
        const val LAST4 = "4321"
        const val TIMEOUT_SECONDS = 30L
    }
}
