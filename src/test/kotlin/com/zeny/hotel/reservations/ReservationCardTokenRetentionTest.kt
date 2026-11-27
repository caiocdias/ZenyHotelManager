package com.zeny.hotel.reservations

import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.CardTokenTestSupport
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.CardTokens
import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.CardTokenPurgeJob
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.reservations.application.ReservationCardTokenRetention
import com.zeny.hotel.rooms.RoomId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.awaitility.core.ConditionTimeoutException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.util.AopTestUtils
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A retenção do token de cartão pela finalidade (D3 e D4 da E20 do M7; Review Focus 3 e 4): o ouvinte do
 * `reservations` dá aos tokens ativos da reserva cancelada, encerrada ou no-show o prazo de expurgo do instante do
 * evento mais `zeny.payments.card-tokens.retention-after-end` (`P30D`), uma vez, e o job os expurga no prazo, não
 * antes; a reativação limpa o prazo, e o cancelamento reentregue depois dela não o devolve (o ouvinte decide pela
 * situação atual da reserva, relida sob a trava dela). O `FAKE_PSP` é o provedor de cartão; o dono é a reserva. O
 * relógio é o controlado e só anda à mão (o contexto é o dos testes do token, que o adiantam); o banco é compartilhado.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList") // as portas da reserva, do token e do job
class ReservationCardTokenRetentionTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val hotelApi: HotelApi,
    @Autowired private val reservationsApi: ReservationsApi,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val tokens: CardTokens,
    @Autowired private val job: CardTokenPurgeJob,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val retention: ReservationCardTokenRetention,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val support = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)
    private val cards = CardTokenTestSupport(jdbc)
    private val today: LocalDate get() = hotelApi.currentBusinessDate()
    private val window: Duration get() = properties.cardTokens.retentionAfterEnd

    @BeforeEach
    fun setUp() {
        iam.enableFakePsp()
    }

    @Test
    @Suppress("LongMethod") // os três fins da reserva, a reentrega e o job antes e no prazo
    fun `cancelling, checking out or marking a no-show gives the active tokens the deadline of the event, once`() {
        val (type, rooms) = support.inventory.roomTypeWithRooms(2, today)
        val plan = planFor(type)
        val guest = guest()
        val cancelled = created(type, plan, today.plusDays(5), today.plusDays(7))
        val checkedOut = created(type, plan, today, today.plusDays(2), holder = guest)
        val noShow = created(type, plan, today, today.plusDays(1))
        val cancelledToken = register(cancelled)
        val removedToken = register(cancelled).also { payments.removeCardToken(it.owner, it.id) }
        val checkedOutToken = register(checkedOut)
        val noShowToken = register(noShow)
        reservationsApi.assignRoom(ReservationId(checkedOut), RoomId(rooms.first()))
        reservationsApi.checkIn(
            ReservationId(checkedOut),
            CheckIn(listOf(CheckInGuest(GuestId(guest), primary = true, travelReason = TRAVEL, transportMode = CAR))),
        )

        val cancelledAt = endNow { with(support.billing) { support.cancel(cancelled).expect(200) } }
        val checkedOutAt = endNow { reservationsApi.checkOut(ReservationId(checkedOut)) }
        val markedAt = endNow { reservationsApi.markNoShow(ReservationId(noShow)).shouldNotBeNull() }
        listOf(cancelled, checkedOut, noShow).forEach { awaitRetention(it, 1) }

        window shouldBe Duration.ofDays(RETENTION_AFTER_END_DAYS)
        cards.purgeAfter(cancelledToken.id) shouldBe cancelledAt + window
        cards.purgeAfter(checkedOutToken.id) shouldBe checkedOutAt + window
        cards.purgeAfter(noShowToken.id) shouldBe markedAt + window
        cards.purgeAfter(removedToken.id).shouldBeNull()
        cards.trail(SCHEDULE, cancelledToken.id) shouldHaveSize 1
        cards.trail(SCHEDULE, removedToken.id).shouldBeEmpty()

        // A reentrega, com outro instante, não muda o prazo; um token gravado depois do fim ganha o do cancelamento
        // gravado na reserva.
        val late = register(cancelled)
        val redeliveredAt = clock.instant().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.MICROS)
        redeliver { it.on(cancelledEvent(cancelled, redeliveredAt)) }
        cards.purgeAfter(cancelledToken.id) shouldBe cancelledAt + window
        cards.purgeAfter(late.id) shouldBe cancelledAt + window
        cards.trail(SCHEDULE, cancelledToken.id) shouldHaveSize 1

        // O job: um microssegundo antes do prazo, nada; no prazo, o token é expurgado uma vez.
        runJobAt((cancelledAt + window).minus(1, ChronoUnit.MICROS), cancelledToken.id)
        cards.status(cancelledToken.id) shouldBe CardTokenStatus.ACTIVE
        runJobAt(cancelledAt + window, cancelledToken.id)
        cards.status(cancelledToken.id) shouldBe CardTokenStatus.PURGED
        cards.row(cancelledToken.id).let {
            it.token.shouldBeNull()
            it.holder.shouldBeNull()
        }
        cards.trail("payments.card-token.purge", cancelledToken.id) shouldHaveSize 1
        cards.status(checkedOutToken.id) shouldBe CardTokenStatus.ACTIVE
    }

    @Test
    fun `reactivating clears the deadline, and a cancellation redelivered afterwards gives none`() {
        val (type, _) = support.inventory.roomTypeWithRooms(1, today)
        val reservation = created(type, planFor(type), today.plusDays(5), today.plusDays(7))
        val token = register(reservation)
        val cancelledAt = endNow { with(support.billing) { support.cancel(reservation).expect(200) } }
        awaitRetention(reservation, 1)
        cards.purgeAfter(token.id) shouldBe cancelledAt + window

        with(support.billing) { support.reactivate(reservation).expect(200) }
        awaitRetention(reservation, 2)
        cards.purgeAfter(token.id).shouldBeNull()
        cards.trail("payments.card-token.cancel-purge", token.id) shouldHaveSize 1

        // O cancelamento reentregue depois da reativação: a reserva está confirmada, então nada de prazo.
        redeliver { it.on(cancelledEvent(reservation, cancelledAt)) }
        cards.purgeAfter(token.id).shouldBeNull()
        cards.trail(SCHEDULE, token.id) shouldHaveSize 1

        // Passado o prazo que ele teve, o token segue ativo: só o teto pela validade (2030) vale.
        runJobAt(cancelledAt + window + Duration.ofDays(1), token.id)
        cards.status(token.id) shouldBe CardTokenStatus.ACTIVE
    }

    @Test
    fun `a cancellation of an earlier cycle redelivered late gives the deadline of the current cancellation`() {
        val (type, _) = support.inventory.roomTypeWithRooms(1, today)
        val reservation = created(type, planFor(type), today.plusDays(5), today.plusDays(7))
        val token = register(reservation)
        val firstAt = endNow { with(support.billing) { support.cancel(reservation).expect(200) } }
        awaitRetention(reservation, 1)
        with(support.billing) { support.reactivate(reservation).expect(200) }
        awaitRetention(reservation, 2)
        val secondAt = endNow { with(support.billing) { support.cancel(reservation).expect(200) } }
        awaitRetention(reservation, 3)
        cards.purgeAfter(token.id) shouldBe secondAt + window

        // O evento do primeiro ciclo entregue de novo: o prazo é o do cancelamento gravado na reserva, não o do evento.
        val late = register(reservation)
        redeliver { it.on(cancelledEvent(reservation, firstAt)) }
        cards.purgeAfter(late.id) shouldBe secondAt + window
        cards.purgeAfter(token.id) shouldBe secondAt + window
    }

    @Test
    fun `a reactivation redelivered with the reservation already closed schedules nothing`() {
        val (type, _) = support.inventory.roomTypeWithRooms(1, today)
        val reservation = created(type, planFor(type), today.plusDays(5), today.plusDays(7))
        endNow { with(support.billing) { support.cancel(reservation).expect(200) } }
        awaitRetention(reservation, 1)
        val late = register(reservation)
        cards.purgeAfter(late.id).shouldBeNull()

        redeliver { it.on(reactivatedEvent(reservation, clock.instant().plus(Duration.ofDays(1)))) }

        cards.purgeAfter(late.id).shouldBeNull()
        cards.trail(SCHEDULE, late.id).shouldBeEmpty()
    }

    private fun planFor(type: UUID): UUID {
        val plan = support.plan(listOf(type))
        support.setPrices(plan.id, listOf(type), today, today.plusDays(PRICED_DAYS))
        return plan.id
    }

    private fun created(
        type: UUID,
        plan: UUID,
        arrival: LocalDate,
        departure: LocalDate,
        holder: UUID = support.guest(),
    ): UUID {
        val booking = support.created(support.booking(holder, support.reservation(type, plan, arrival, departure)))
        return UUID.fromString(booking["reservations"][0]["id"].asString())
    }

    /** Um hóspede com a data de nascimento, que o check-in exige. */
    private fun guest(): UUID =
        UUID.fromString(
            support.guests
                .createGuest(
                    support.guests.createBody(
                        profile =
                            support.guests.profileBody(
                                fullName = "Hóspede ${UuidV7.generate().toString().takeLast(8)}",
                                extra = mapOf("birthDate" to LocalDate.of(1990, 5, 20)),
                            ),
                        documents = emptyList(),
                    ),
                )["id"]
                .asString(),
        )

    private fun register(reservation: UUID): CardTokenView =
        payments.registerCardToken(cards.newCardToken(CardTokenOwner(CardTokenOwnerType.RESERVATION, reservation)))

    /** Anda o relógio um segundo, roda o fim da reserva e devolve o instante dele (o relógio não anda sozinho). */
    private fun endNow(end: () -> Any?): Instant {
        clock.advance(Duration.ofSeconds(1))
        val at = clock.instant().truncatedTo(ChronoUnit.MICROS)
        end()
        return at
    }

    /** O ouvinte chamado de novo (a reentrega do outbox), na transação própria, como o `@ApplicationModuleListener`. */
    private fun redeliver(call: (ReservationCardTokenRetention) -> Unit) {
        val direct = AopTestUtils.getTargetObject<ReservationCardTokenRetention>(retention)
        transactions.executeWithoutResult { call(direct) }
    }

    /** O cancelamento da [reservation] em [at] (o ouvinte só lê a reserva e o instante). */
    private fun cancelledEvent(
        reservation: UUID,
        at: Instant,
    ) = ReservationCancelled(
        reservationId = reservation,
        bookingId = UuidV7.generate(),
        previousStatus = ReservationStatus.CONFIRMED,
        roomTypeId = UuidV7.generate(),
        arrival = today,
        departure = today.plusDays(1),
        dayUse = false,
        reason = CancellationReason.GUEST_REQUEST,
        penaltyCharged = false,
        penaltyWaived = false,
        version = 2,
        cancelledAt = at,
    )

    /** A reativação da [reservation] em [at] (o ouvinte só lê a reserva e o instante). */
    private fun reactivatedEvent(
        reservation: UUID,
        at: Instant,
    ) = ReservationReactivated(
        reservationId = reservation,
        bookingId = UuidV7.generate(),
        previousStatus = ReservationStatus.CANCELLED,
        roomTypeId = UuidV7.generate(),
        arrival = today,
        departure = today.plusDays(1),
        dayUse = false,
        version = 3,
        reactivatedAt = at,
    )

    /** Espera as [count] publicações do ouvinte para a [reservation] terminarem (uma `FAILED` não conta). */
    private fun awaitRetention(
        reservation: UUID,
        count: Int,
    ) {
        try {
            await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until { completed(reservation) == count }
        } catch (expired: ConditionTimeoutException) {
            withClue("ouvinte da retenção da reserva $reservation: ${expired.message}") {
                completed(reservation) shouldBe count
            }
        }
    }

    private fun completed(reservation: UUID): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication WHERE completion_date IS NOT NULL " +
                    "AND listener_id LIKE :listener AND serialized_event LIKE :reservation",
            ).param("listener", "%reservations.application.ReservationCardTokenRetention%")
            .param("reservation", "%\"reservationId\":\"$reservation\"%")
            .query(Int::class.java)
            .single()

    /**
     * Leva o relógio a [instant] e roda o job, depois de expurgar os tokens devidos de outros testes (o banco é
     * compartilhado e o lote é limitado), menos o [mine].
     */
    private fun runJobAt(
        instant: Instant,
        mine: CardTokenId,
    ) {
        clock.advance(Duration.between(clock.instant(), instant))
        val cutoff = CardToken.ceilingCutoff(clock.instant(), hotelApi.timezone(), properties.cardTokens.retention)
        cards.due(clock.instant(), cutoff).filter { it != mine }.forEach { tokens.purge(it) }
        job.run()
    }

    private companion object {
        const val SCHEDULE = "payments.card-token.schedule-purge"
        const val TRAVEL = "LAZER"
        const val CAR = "AUTOMOVEL"
        const val RETENTION_AFTER_END_DAYS = 30L
        const val PRICED_DAYS = 10L
        const val TIMEOUT_SECONDS = 30L
    }
}
