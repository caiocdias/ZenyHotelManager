package com.zeny.hotel.fnrh

import com.zeny.hotel.fnrh.application.FnrhRemoteIds
import com.zeny.hotel.fnrh.application.FnrhSubmissionSender
import com.zeny.hotel.fnrh.application.FnrhSubmissionStore
import com.zeny.hotel.fnrh.domain.FnrhOperation
import com.zeny.hotel.frontdesk.FrontdeskTestSupport
import com.zeny.hotel.guests.GuestsTestSupport.Companion.newCpf
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeService
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsApi
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.testsupport.FnrhTestServer
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.enableFnrh
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID

/**
 * O expurgo dos dados sensíveis da FNRH ponta a ponta (M8 E16, Task 2): check-in e check-out reais, o relógio
 * adiantado, a fila da FNRH que retém (sem teto e até o teto) e o hóspede expurgado que volta.
 */
@IntegrationTest
@Import(
    IamTestConfiguration::class,
    InventoryTestConfiguration::class,
    MutableClockConfiguration::class,
    FnrhShortReadTimeoutConfiguration::class,
)
@Suppress("LongParameterList") // as portas e os apoios do fluxo real
class FnrhSensitiveDataPurgeEndToEndTest(
    @Autowired iam: IamTestSupport,
    @Autowired jdbc: JdbcClient,
    @Autowired hotelApi: HotelApi,
    @Autowired reservationsApi: ReservationsApi,
    @Autowired sender: FnrhSubmissionSender,
    @Autowired store: FnrhSubmissionStore,
    @Autowired remoteIds: FnrhRemoteIds,
    @Autowired clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired tx: TransactionTemplate,
    @Autowired roomsApi: RoomsApi,
    @Autowired private val purge: GuestSensitiveDataPurgeService,
) : FnrhReservationSendTestBase(
        iam,
        jdbc,
        hotelApi,
        reservationsApi,
        sender,
        store,
        remoteIds,
        clock,
        mockMvc,
        jsonMapper,
        tx,
    ) {
    private val frontdesk = FrontdeskTestSupport(iam, support, hotelApi, roomsApi, jsonMapper)
    private val iamSupport = iam

    @Test
    fun `checked out guest is purged thirty days after check-out`() {
        val guest = fnrhGuest()
        stayAndCheckOut(guest)

        advance(Duration.ofDays(29))
        run()
        sensitiveOf(guest).shouldNotBeNull()

        advance(Duration.ofDays(2))
        run()
        sensitiveOf(guest).shouldBeNull()
        genderDescriptionOf(guest).shouldBeNull()
    }

    @Test
    fun `in house guest is not purged`() {
        val guest = fnrhGuest()
        val stay = frontdesk.stay()
        val booked = stay.book(guest, departure = today.plusDays(2))
        stay.ready()
        checkIn(booked.id, guest)

        advance(Duration.ofDays(31))
        run()

        sensitiveOf(guest).shouldNotBeNull()
    }

    @Test
    fun `pending submission with integration configured holds the purge until it is sent`() {
        iamSupport.enableFnrh()
        val guest = fnrhGuest()
        val id = stayAndCheckOut(guest)

        advance(Duration.ofDays(90))
        run().heldFnrhBlocking shouldBeGreaterThanOrEqualTo 1
        sensitiveOf(guest).shouldNotBeNull()

        jdbc
            .sql("UPDATE fnrh.submission SET status = 'SENT', in_flight = false WHERE reservation_id = :id")
            .param("id", id)
            .update()
        run()

        sensitiveOf(guest).shouldBeNull()
    }

    @Test
    fun `failed submission holds only until the cap and stays failed in the list`() {
        iamSupport.enableFnrh()
        val guest = fnrhGuest()
        val id = stayAndCheckOut(guest)
        jdbc
            .sql(
                "UPDATE fnrh.submission SET status = 'FAILED', last_failure = 'SERVER_ERROR', in_flight = false " +
                    "WHERE reservation_id = :id AND operation = 'REGISTER_RESERVATION'",
            ).param("id", id)
            .update()

        advance(Duration.ofDays(31))
        run().heldFnrhCapped shouldBeGreaterThanOrEqualTo 1
        sensitiveOf(guest).shouldNotBeNull()
        advance(Duration.ofDays(28))
        run()
        sensitiveOf(guest).shouldNotBeNull()

        advance(Duration.ofDays(2))
        run().purgedPastCap shouldBeGreaterThanOrEqualTo 1
        sensitiveOf(guest).shouldBeNull()
        val failed = rows(id).single { it.operation == FnrhOperation.REGISTER_RESERVATION }
        listedIds("FAILED") shouldContain failed.id.toString()
    }

    @Test
    fun `returning purged guest gets REQUIRED without decrypt error`() {
        val guest = fnrhGuest()
        stayAndCheckOut(guest)
        advance(Duration.ofDays(31))
        run()
        sensitiveOf(guest).shouldBeNull()
        advance(Duration.ofDays(31).negated())

        val stay = frontdesk.stay()
        val booked = stay.book(guest, departure = today)
        stay.ready()
        val id = booked.id
        checkIn(id, guest)
        awaitSubmission(id, FnrhOperation.REGISTER_RESERVATION)
        val checkIn = awaitSubmission(id, FnrhOperation.CHECK_IN)
        iamSupport.enableFnrh()
        FnrhTestServer.stubRegisterReservation_v2_4(remoteId())

        sender.send(id).invalid shouldBe 1

        val errors =
            jdbc
                .sql("SELECT field, code FROM fnrh.submission_error WHERE submission_id = :id AND guest_id = :guest")
                .param("id", checkIn.id)
                .param("guest", guest)
                .query { rs, _ -> rs.getString("field") to rs.getString("code") }
                .list()
        // Raça/cor e deficiência faltando saem como o erro neutro (nem a tabela nem a API nomeiam o campo sensível).
        errors shouldContain ("person.sensitiveData" to "INVALID_VALUE")
        errors shouldContain ("person.genderDescription" to "REQUIRED")
    }

    // --- Apoio ----------------------------------------------------------------------------------------------------

    private fun run() = purge.run(SensitiveDataPurgeMode.PURGE)

    /** Um hóspede com CPF, gênero `OTHER` com descrição, raça/cor e deficiência. */
    private fun fnrhGuest(): UUID =
        UUID.fromString(
            support.guests
                .createGuest(
                    support.guests.createBody(
                        profile =
                            support.guests.profileBody(
                                extra =
                                    mapOf(
                                        "birthDate" to java.time.LocalDate.of(1988, 3, 14),
                                        "nationality" to "BR",
                                        "gender" to "OTHER",
                                        "genderDescription" to "Pessoa agênero",
                                    ),
                            ),
                        documents = listOf(support.guests.document("CPF", newCpf())),
                        sensitiveData = mapOf("raceColor" to "BROWN", "disability" to "VISUAL"),
                    ),
                )["id"]
                .asString(),
        )

    private fun checkIn(
        reservation: UUID,
        guest: UUID,
    ) {
        with(support.billing) {
            call(
                POST,
                "/api/v1/reservations/$reservation/check-in",
                iam.asAdmin(),
                mapOf(
                    "guests" to
                        listOf(
                            mapOf(
                                "guestId" to guest,
                                "primary" to true,
                                "travelReason" to "LAZER_FERIAS",
                                "transportMode" to "AUTOMOVEL",
                                "minorAuthorization" to null,
                            ),
                        ),
                ),
            ).expect(200)
        }
    }

    /** Uma estadia de day use com o check-in e o check-out reais; devolve a reserva. */
    private fun stayAndCheckOut(guest: UUID): UUID {
        val stay = frontdesk.stay()
        val booked = stay.book(guest, departure = today)
        stay.ready()
        checkIn(booked.id, guest)
        awaitSubmission(booked.id, FnrhOperation.CHECK_IN)
        frontdesk.pay(booked.folio, frontdesk.cashier(), "400.00")
        with(support.billing) {
            call(POST, "/api/v1/reservations/${booked.id}/check-out", iam.asAdmin(), null).expect(200)
        }
        awaitSubmission(booked.id, FnrhOperation.CHECK_OUT)
        return booked.id
    }

    private fun sensitiveOf(guest: UUID): String? =
        jdbc
            .sql("SELECT sensitive_data FROM guests.guest WHERE id = :id")
            .param("id", guest)
            .query { rs, _ -> java.util.Optional.ofNullable(rs.getString(1)) }
            .single()
            .orElse(null)

    private fun genderDescriptionOf(guest: UUID): String? =
        jdbc
            .sql("SELECT gender_description FROM guests.guest WHERE id = :id")
            .param("id", guest)
            .query { rs, _ -> java.util.Optional.ofNullable(rs.getString(1)) }
            .single()
            .orElse(null)

    /** Os ids de `GET /api/v1/fnrh/submissions?status=...`, todas as páginas, como o administrador. */
    private fun listedIds(status: String): Set<String> {
        val ids = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val url = "/api/v1/fnrh/submissions?status=$status&limit=100" + cursor?.let { "&cursor=$it" }.orEmpty()
            val page = with(iamSupport) { call(GET, url, asAdmin()).ok() }
            page["items"].values().forEach { ids += it["id"].asString() }
            cursor = page["nextCursor"].takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        return ids
    }
}
