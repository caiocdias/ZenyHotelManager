package com.zeny.hotel.reservations

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.CardTokenTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.shared.IDEMPOTENT_REPLAYED_HEADER
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.awaitility.Awaitility.await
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
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O token de cartão pela reserva (D4 da E20 do M7; Review Focus 1 a 3): registrar, listar e remover com a permissão
 * certa, a resposta de escrita (e a guardada pela `Idempotency-Key`) sem o token nem o titular, a lista com o titular só
 * no `ACTIVE`, o PAN recusado sem eco e sem gravar, o corpo estrito, as situações da reserva que não aceitam token, o
 * token de outra reserva, o contrato sem `DELETE` e o registro simultâneo ao cancelamento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList", "TooManyFunctions")
class ReservationCardTokensApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotelApi: HotelApi,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val billing = support.billing
    private val cards = CardTokenTestSupport(jdbc)
    private val today: LocalDate get() = hotelApi.currentBusinessDate()

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    fun `registering, listing and removing never return the token and writes never return the holder`() {
        val reservation = reservation()
        val token = cards.newToken()
        val key = UuidV7.generate().toString()

        val created = register(reservation, body(token), key = key)
        val createdBody = created.contentAsString
        val node = billing.run { created.expect(201) }
        createdBody shouldNotContain token
        createdBody shouldNotContain HOLDER
        node.has("holderName") shouldBe false
        node.has("token") shouldBe false
        node["brand"].asString() shouldBe "VISA"
        node["last4"].asString() shouldBe "4242"
        node["status"].asString() shouldBe "ACTIVE"
        val id = UUID.fromString(node["id"].asString())
        cards.row(CardTokenId(id)).token.shouldNotBeNull() shouldNotContain token

        // A resposta guardada pela Idempotency-Key também não leva o token nem o titular.
        val replay = register(reservation, body(token), key = key)
        replay.getHeader(IDEMPOTENT_REPLAYED_HEADER) shouldBe "true"
        replay.contentAsString shouldNotContain token
        replay.contentAsString shouldNotContain HOLDER
        cards.rows(owner(reservation)) shouldBe 1

        val listed = list(reservation)
        listed.contentAsString shouldNotContain token
        val items = billing.run { listed.expect(200) }["items"]
        items shouldHaveSize 1
        items[0]["holderName"].asString() shouldBe HOLDER
        items[0]["status"].asString() shouldBe "ACTIVE"

        val removed = remove(reservation, id)
        removed.contentAsString shouldNotContain HOLDER
        removed.contentAsString shouldNotContain token
        billing.run { removed.expect(200) }["status"].asString() shouldBe "REMOVED"
        val after = billing.run { list(reservation).expect(200) }["items"]
        after shouldHaveSize 1
        after[0]["status"].asString() shouldBe "REMOVED"
        after[0].has("holderName") shouldBe true
        after[0]["holderName"].isNull shouldBe true
        cards.row(CardTokenId(id)).token.shouldBeNull()
        billing.run { remove(reservation, id).problem(409, "CARD_TOKEN_NOT_ACTIVE") }

        val trail = trail(id)
        trail shouldHaveSize 2
        trail.forEach {
            it shouldNotContain token
            it shouldNotContain HOLDER
        }
    }

    @Test
    fun `the permissions are read for the list and manage for the writes, and without them it is 403`() {
        val reservation = reservation()
        val reader =
            iam.asTestUser(
                iam.createUserWith(TestGrant(definition(ReservationsPermissions.RESERVATIONS_READ), ALL)),
            )
        val manager =
            iam.asTestUser(
                iam.createUserWith(TestGrant(definition(ReservationsPermissions.RESERVATIONS_MANAGE), ALL)),
            )
        val stranger = iam.asTestUser(iam.createUser())
        val id = registered(reservation)

        billing.run {
            list(reservation, reader).expect(200)
            list(reservation, manager).problem(403, "PERMISSION_DENIED")
            list(reservation, stranger).problem(403, "PERMISSION_DENIED")
            register(reservation, body(cards.newToken()), reader).problem(403, "PERMISSION_DENIED")
            register(reservation, body(cards.newToken()), stranger).problem(403, "PERMISSION_DENIED")
            remove(reservation, id, reader).problem(403, "PERMISSION_DENIED")
            remove(reservation, id, stranger).problem(403, "PERMISSION_DENIED")
            register(reservation, body(cards.newToken()), manager).expect(201)
            remove(reservation, id, manager).expect(200)
        }
    }

    @Test
    fun `a card number in any text field is 400 CARD_NUMBER_NOT_ACCEPTED, without echo and without storing`() {
        val reservation = reservation()
        val pan = "4111111111111111"
        val spaced = "4111 1111 1111 1111"
        listOf(
            body(token = pan),
            body(token = "tok_4111-1111-1111-1111"),
            body(brand = spaced),
            body(last4 = pan),
            body(holder = spaced),
            body(holder = pan),
        ).forEach { request ->
            val response = register(reservation, request)
            billing.run { response.problem(400, "CARD_NUMBER_NOT_ACCEPTED") }
            response.contentAsString shouldNotContain "4111"
        }
        cards.rows(owner(reservation)) shouldBe 0
    }

    @Test
    fun `the body is strict and a malformed field is 400 VALIDATION_FAILED`() {
        val reservation = reservation()
        val valid = body(cards.newToken())

        listOf(
            valid + ("extra" to "x"),
            valid + ("token" to 12345678),
            valid + ("holderName" to 7),
            valid + ("expiryMonth" to "12"),
            valid + ("expiryYear" to 2030.5),
            valid + ("brand" to null),
            valid - "last4",
        ).forEach { request ->
            val response = register(reservation, request)
            billing.run { response.problem(400, "VALIDATION_FAILED") }
        }
        billing.run {
            register(reservation, body(cards.newToken(), holder = "Maria 2")).problem(
                400,
                "PAYMENT_CARD_TOKEN_INVALID",
            )
        }
        cards.rows(owner(reservation)) shouldBe 0
    }

    @Test
    fun `an unknown reservation is 404 and a closed one refuses the registration but still lists and removes`() {
        val unknown = UuidV7.generate()
        billing.run {
            list(unknown).problem(404, "RESERVATION_NOT_FOUND")
            register(unknown, body(cards.newToken())).problem(404, "RESERVATION_NOT_FOUND")
            remove(unknown, UuidV7.generate()).problem(404, "RESERVATION_NOT_FOUND")
        }

        val cancelled = reservation()
        val checkedOut = reservation()
        val noShow = reservation(arrival = today, departure = today.plusDays(1))
        val keptByCancelled = registered(cancelled)
        support.cancel(cancelled).status shouldBe 200
        support.forceCheckedOut(checkedOut)
        support.status(checkedOut) shouldBe "CHECKED_OUT"
        jdbc
            .sql("UPDATE reservations.reservation SET status = 'NO_SHOW' WHERE id = :id")
            .param("id", noShow)
            .update()

        listOf(cancelled, checkedOut, noShow).forEach { id ->
            val response = register(id, body(cards.newToken()))
            billing.run { response.problem(409, "RESERVATION_CARD_TOKEN_NOT_ALLOWED") }
            cards.rows(owner(id)) shouldBe if (id == cancelled) 1 else 0
        }
        billing.run {
            list(cancelled).expect(200)["items"] shouldHaveSize 1
            remove(cancelled, keptByCancelled).expect(200)["status"].asString() shouldBe "REMOVED"
        }
    }

    @Test
    fun `removing the token of another reservation is 404 CARD_TOKEN_NOT_FOUND and keeps it active`() {
        val mine = reservation()
        val other = reservation()
        val token = registered(other)

        billing.run { remove(mine, token).problem(404, "CARD_TOKEN_NOT_FOUND") }
        billing.run { remove(mine, UuidV7.generate()).problem(404, "CARD_TOKEN_NOT_FOUND") }
        billing.run { list(other).expect(200)["items"][0]["status"].asString() shouldBe "ACTIVE" }
        billing.run { list(mine).expect(200)["items"] shouldHaveSize 0 }
    }

    @Test
    fun `the contract has the three operations and no delete on card-tokens`() {
        val contract = java.io.File("api/openapi.yaml").readText()
        val paths = contract.substringAfter("\npaths:\n").substringBefore("\ncomponents:")
        val blocks = Regex("(?m)^ {2}(/\\S+):\\n((?: {4,}.*\\n|\\n)*)").findAll(paths).toList()
        val cardTokenPaths = blocks.filter { it.groupValues[1].contains("card-tokens") }

        cardTokenPaths.map { it.groupValues[1] } shouldHaveSize 2
        cardTokenPaths.forEach { it.groupValues[2] shouldNotContain "    delete:" }
        listOf("listReservationCardTokens", "registerReservationCardToken", "removeReservationCardToken").forEach {
            contract shouldContain "operationId: $it"
        }
    }

    @Test
    fun `a registration at the same time as the cancellation is refused or gets the purge deadline`() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(ROUNDS) {
                val reservation = reservation()
                val start = CountDownLatch(1)
                val registration =
                    executor.submit<MockHttpServletResponse> {
                        start.await()
                        register(reservation, body(cards.newToken()))
                    }
                val cancellation =
                    executor.submit<MockHttpServletResponse> {
                        start.await()
                        support.cancel(reservation)
                    }
                start.countDown()
                val registered = registration.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                cancellation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).status shouldBe 200

                when (registered.status) {
                    409 -> {
                        billing.run { registered.problem(409, "RESERVATION_CARD_TOKEN_NOT_ALLOWED") }
                        cards.rows(owner(reservation)) shouldBe 0
                    }

                    201 -> {
                        val id = CardTokenId(UUID.fromString(billing.run { registered.expect(201) }["id"].asString()))
                        await()
                            .atMost(Duration.ofSeconds(TIMEOUT_SECONDS))
                            .until { cards.purgeAfter(id) != null }
                    }

                    else -> {
                        error("registro simultâneo ao cancelamento: ${registered.status}")
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    // --- apoio ---

    private fun reservation(
        arrival: LocalDate = today.plusDays(5),
        departure: LocalDate = today.plusDays(7),
    ): UUID {
        val (type, _) = support.inventory.roomTypeWithRooms(1, today)
        val plan = support.plan(listOf(type))
        support.setPrices(plan.id, listOf(type), today, today.plusDays(PRICED_DAYS))
        val booking =
            support.created(
                support.booking(support.guest(), support.reservation(type, plan.id, arrival, departure)),
            )
        return UUID.fromString(booking["reservations"][0]["id"].asString())
    }

    private fun owner(reservation: UUID) = CardTokenOwner(CardTokenOwnerType.RESERVATION, reservation)

    private fun registered(reservation: UUID): UUID =
        UUID.fromString(billing.run { register(reservation, body(cards.newToken())).expect(201) }["id"].asString())

    @Suppress("LongParameterList") // um campo por parâmetro, com os valores válidos como padrão
    private fun body(
        token: String = cards.newToken(),
        brand: String = "visa",
        last4: String = "4242",
        holder: String = HOLDER,
        month: Int = 12,
        year: Int = 2030,
    ): Map<String, Any?> =
        mapOf(
            "token" to token,
            "brand" to brand,
            "last4" to last4,
            "holderName" to holder,
            "expiryMonth" to month,
            "expiryYear" to year,
        )

    private fun register(
        reservation: UUID,
        body: Map<String, Any?>,
        auth: org.springframework.test.web.servlet.request.RequestPostProcessor = iam.asAdmin(),
        key: String = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/reservations/$reservation/card-tokens", auth, body, idempotencyKey = key)

    private fun list(
        reservation: UUID,
        auth: org.springframework.test.web.servlet.request.RequestPostProcessor = iam.asAdmin(),
    ): MockHttpServletResponse = billing.call(GET, "/api/v1/reservations/$reservation/card-tokens", auth)

    private fun remove(
        reservation: UUID,
        token: UUID,
        auth: org.springframework.test.web.servlet.request.RequestPostProcessor = iam.asAdmin(),
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/reservations/$reservation/card-tokens/$token/remove", auth)

    private fun trail(token: UUID): List<String> =
        jdbc
            .sql(
                "SELECT concat(action, ' ', CAST(before_state AS text), ' ', CAST(after_state AS text)) " +
                    "FROM audit.audit_entry WHERE entity_type = 'reservations.card-token' AND entity_id = :id",
            ).param("id", token.toString())
            .query(String::class.java)
            .list()
            .filterNotNull()

    private companion object {
        const val HOLDER = "Maria da Silva"
        const val PRICED_DAYS = 10L
        const val ROUNDS = 4
        const val TIMEOUT_SECONDS = 30L

        fun definition(code: com.zeny.hotel.shared.PermissionCode) =
            ReservationsPermissions.permissions.single { it.code == code }
    }
}
