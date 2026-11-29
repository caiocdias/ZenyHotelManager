package com.zeny.hotel.reservations

import com.zeny.hotel.frontdesk.FrontdeskTestSupport
import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.reservations.application.ReservationsGuestStayHistory
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import java.util.UUID

/**
 * A porta de estadia do expurgo dos dados sensíveis (M8 E16, Task 2): hospedado, último check-out, hóspede que saiu
 * antes de uma reserva compartilhada, reservas que não contam como saída e a trava só com `forUpdate`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, InventoryTestConfiguration::class)
@Suppress("LongParameterList") // as portas e os apoios do fluxo real
class ReservationsGuestStayHistoryTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotelApi: HotelApi,
    @Autowired roomsApi: RoomsApi,
    @Autowired private val reservationsApi: ReservationsApi,
    @Autowired private val history: ReservationsGuestStayHistory,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val frontdesk = FrontdeskTestSupport(iam, support, hotelApi, roomsApi, jsonMapper)
    private val today: LocalDate get() = hotelApi.currentBusinessDate()

    @Test
    fun `in house guest reports in house`() {
        val booked = frontdesk.stay().checkedIn(departure = today.plusDays(2))

        val status = history.stayStatus(listOf(GuestId(holderOf(booked.id))), forUpdate = false)

        status.inHouse shouldBe true
        status.lastCheckOutAt.shouldBeNull()
    }

    @Test
    fun `checked out guest reports last check-out instant`() {
        val booked = frontdesk.stay().checkedIn(departure = today)
        frontdesk.pay(booked.folio, frontdesk.cashier(), "400.00")
        with(support.billing) {
            call(POST, "/api/v1/reservations/${booked.id}/check-out", iam.asAdmin(), null).expect(200)
        }
        val checkedOutAt =
            checkNotNull(reservationsApi.reservation(ReservationId(booked.id))).guests.map { it.checkedOutAt }.single()

        val status = history.stayStatus(listOf(GuestId(holderOf(booked.id))), forUpdate = false)

        status.inHouse shouldBe false
        status.lastCheckOutAt shouldBe checkedOutAt
    }

    @Test
    fun `guest who left a shared reservation earlier is not in house`() {
        val shared = sharedReservation()
        val (reservation, holder, companion) = Triple(shared.id, shared.holder, shared.companion)
        support.forceInHouse(reservation, shared.room)
        jdbc
            .sql(
                "UPDATE reservations.reservation_guest SET checked_in_at = now(), checked_out_at = now() " +
                    "WHERE reservation_id = :id AND guest_id = :guest",
            ).param("id", reservation)
            .param("guest", holder)
            .update()

        val left = history.stayStatus(listOf(GuestId(holder)), forUpdate = false)
        val staying = history.stayStatus(listOf(GuestId(companion)), forUpdate = false)

        left.inHouse shouldBe false
        left.lastCheckOutAt shouldBe
            jdbc
                .sql(
                    "SELECT checked_out_at FROM reservations.reservation_guest " +
                        "WHERE reservation_id = :id AND guest_id = :g",
                ).param("id", reservation)
                .param("g", holder)
                .query(java.sql.Timestamp::class.java)
                .single()
                .toInstant()
        staying.inHouse shouldBe true
        staying.lastCheckOutAt.shouldBeNull()
    }

    @Test
    fun `cancelled and no-show do not count as check-out`() {
        val (cancelled, cancelledHolder) = sharedReservation()
        val (noShow, noShowHolder) = sharedReservation()
        with(support.billing) { support.cancel(cancelled).expect(200) }
        jdbc.sql("UPDATE reservations.reservation SET status = 'NO_SHOW' WHERE id = :id").param("id", noShow).update()

        val status = history.stayStatus(listOf(GuestId(cancelledHolder), GuestId(noShowHolder)), forUpdate = false)

        status.inHouse shouldBe false
        status.lastCheckOutAt.shouldBeNull()
    }

    @Test
    fun `without forUpdate takes no lock`() {
        val guest = UUID.randomUUID()
        val other =
            TransactionTemplate(transactions.transactionManager!!).apply {
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            }

        fun lockedByAnother(forUpdate: Boolean): Boolean =
            checkNotNull(
                transactions.execute {
                    history.stayStatus(listOf(GuestId(guest)), forUpdate)
                    other.execute {
                        !jdbc
                            .sql("SELECT pg_try_advisory_xact_lock(hashtext('reservations.guest'), hashtext(:id))")
                            .param("id", guest.toString())
                            .query(Boolean::class.java)
                            .single()
                    }
                },
            )

        lockedByAnother(forUpdate = false) shouldBe false
        lockedByAnother(forUpdate = true) shouldBe true
    }

    private fun holderOf(reservation: UUID): UUID =
        jdbc
            .sql(
                "SELECT b.holder_guest_id FROM reservations.booking b JOIN reservations.reservation r " +
                    "ON r.booking_id = b.id WHERE r.id = :id",
            ).param("id", reservation)
            .query(UUID::class.java)
            .single()

    /** Uma reserva futura com dois hóspedes (o titular e outro): o id, o titular e o acompanhante. */
    private fun sharedReservation(): SharedReservation {
        val (type, rooms) = support.inventory.roomTypeWithRooms(1, today)
        val plan = support.plan(listOf(type))
        support.setPrices(plan.id, listOf(type), today, today.plusDays(PRICED_DAYS))
        val holder = frontdesk.guest()
        val companion = frontdesk.guest()
        val arrival = today.plusDays(2)
        val created =
            support.created(
                support.booking(
                    holder,
                    support.reservation(
                        type,
                        plan.id,
                        arrival,
                        arrival.plusDays(2),
                        2,
                        guests =
                            listOf(
                                holder to true,
                                companion to false,
                            ),
                    ),
                ),
            )["reservations"][0]
        return SharedReservation(UUID.fromString(created["id"].asString()), holder, companion, rooms.first())
    }

    private data class SharedReservation(
        val id: UUID,
        val holder: UUID,
        val companion: UUID,
        val room: UUID,
    )

    private companion object {
        const val PRICED_DAYS = 30L
    }
}
