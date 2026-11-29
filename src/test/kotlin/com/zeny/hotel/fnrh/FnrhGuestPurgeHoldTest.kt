package com.zeny.hotel.fnrh

import com.zeny.hotel.fnrh.application.FnrhGuestPurgeHold
import com.zeny.hotel.fnrh.application.FnrhRemoteIds
import com.zeny.hotel.fnrh.application.FnrhSubmissionSender
import com.zeny.hotel.fnrh.application.FnrhSubmissionStore
import com.zeny.hotel.fnrh.domain.FnrhOperation
import com.zeny.hotel.guests.FnrhPurgeHold
import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.reservations.InventoryTestConfiguration
import com.zeny.hotel.reservations.ReservationsApi
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.enableFnrh
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * A retenção do expurgo dos dados sensíveis pela fila da FNRH (M8 E16, Task 2, D-E16-4): por reserva do hóspede, a
 * cabeça não resolvida da fila decide; sem a integração configurada, nada retém.
 */
@IntegrationTest
@Import(
    IamTestConfiguration::class,
    InventoryTestConfiguration::class,
    MutableClockConfiguration::class,
    FnrhShortReadTimeoutConfiguration::class,
)
@Suppress("LongParameterList") // as portas e os apoios do fluxo real
class FnrhGuestPurgeHoldTest(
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
    @Autowired private val purgeHold: FnrhGuestPurgeHold,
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
    private val iamSupport = iam

    @Test
    fun `pending head with integration configured is blocking`() {
        val id = reservation()
        iamSupport.enableFnrh()

        holdOf(holderOf(id)) shouldBe FnrhPurgeHold.BLOCKING
    }

    @Test
    fun `pending without integration does not hold`() {
        val id = reservation()

        holdOf(holderOf(id)).shouldBeNull()
    }

    @Test
    fun `failed or invalid head is capped including pendings behind it`() {
        iamSupport.enableFnrh()
        for (status in listOf("FAILED", "INVALID")) {
            val id = reservation()
            recordUpdate(id)
            setStatus(id, FnrhOperation.REGISTER_RESERVATION, status)
            rows(id).count { it.status.name == "PENDING" } shouldBe 1

            holdOf(holderOf(id)) shouldBe FnrhPurgeHold.CAPPED
        }
    }

    @Test
    fun `sent cancelled dismissed do not hold`() {
        iamSupport.enableFnrh()
        for (status in listOf("SENT", "CANCELLED", "DISMISSED")) {
            val id = reservation()
            setStatus(id, FnrhOperation.REGISTER_RESERVATION, status)

            holdOf(holderOf(id)).shouldBeNull()
        }
    }

    @Test
    fun `blocking reservation wins over capped reservation`() {
        iamSupport.enableFnrh()
        val first = reservation()
        val shared = holderOf(first)
        val second = reservation(extraGuests = listOf(shared))
        setStatus(second, FnrhOperation.REGISTER_RESERVATION, "FAILED")

        holdOf(shared) shouldBe FnrhPurgeHold.BLOCKING

        setStatus(first, FnrhOperation.REGISTER_RESERVATION, "INVALID")

        holdOf(shared) shouldBe FnrhPurgeHold.CAPPED

        setStatus(first, FnrhOperation.REGISTER_RESERVATION, "SENT")
        setStatus(second, FnrhOperation.REGISTER_RESERVATION, "SENT")

        holdOf(shared).shouldBeNull()
    }

    private fun holdOf(guest: UUID): FnrhPurgeHold? = tx.execute { purgeHold.hold(listOf(GuestId(guest))) }

    private fun holderOf(reservation: UUID): UUID =
        jdbc
            .sql(
                "SELECT b.holder_guest_id FROM reservations.booking b JOIN reservations.reservation r " +
                    "ON r.booking_id = b.id WHERE r.id = :id",
            ).param("id", reservation)
            .query(UUID::class.java)
            .single()

    private fun setStatus(
        reservation: UUID,
        operation: FnrhOperation,
        status: String,
    ) {
        jdbc
            .sql(
                "UPDATE fnrh.submission SET status = :status, in_flight = false WHERE reservation_id = :id " +
                    "AND operation = :operation",
            ).param("status", status)
            .param("id", reservation)
            .param("operation", operation.name)
            .update()
    }
}
