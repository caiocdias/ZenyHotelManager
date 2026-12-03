package com.zeny.hotel.endofday

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.CardPreAuthorizationId
import com.zeny.hotel.billing.CardPreAuthorizationStatus
import com.zeny.hotel.billing.CardPreAuthorizationSummary
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.IntegratedDepositExpiry
import com.zeny.hotel.endofday.application.CardPreAuthorizationsProperties
import com.zeny.hotel.endofday.application.EndOfDayStepContext
import com.zeny.hotel.endofday.application.EndOfDayStepOutcome
import com.zeny.hotel.endofday.application.steps.CardPreAuthorizationsStep
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.hotel.OperationalSettings
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A etapa `card-pre-authorizations` sem banco, com o `BillingApi` e a `HotelApi` falsos (M7 E28, D2 e D6): a janela é
 * de agora (inclusive) ao vencimento do próximo fechamento mais o horizonte (exclusive), sem buraco entre execuções e
 * sem janela vazia no fechamento atrasado; sem caução a apontar, `NOT_APPLICABLE`; o corte de 1000 vira pendência.
 */
class CardPreAuthorizationsStepWindowTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val date = LocalDate.parse("2026-12-02")

    /** O fechamento de 03/12 vence em 04/12 às 03:00 no fuso do hotel (06:00Z). */
    private val nextDue = Instant.parse("2026-12-04T06:00:00Z")
    private val folio = FolioId(UuidV7.generate())

    private val raised = mutableListOf<Triple<String, String?, String>>()
    private val fromSlots = mutableListOf<Instant>()
    private val toSlots = mutableListOf<Instant>()

    private fun step(
        now: Instant,
        manual: List<CardPreAuthorizationSummary> = emptyList(),
        integrated: List<IntegratedDepositExpiry> = emptyList(),
        horizon: Duration = Duration.ofDays(1),
        closingTime: LocalTime = LocalTime.of(3, 0),
    ): CardPreAuthorizationsStep {
        val billing = mockk<BillingApi>()
        val from = slot<Instant>()
        val to = slot<Instant>()
        every { billing.cardPreAuthorizationsExpiring(capture(from), capture(to)) } answers {
            fromSlots += from.captured
            toSlots += to.captured
            manual
        }
        every { billing.cardAuthorizationRequestsExpiring(any(), any()) } returns integrated
        val hotel = mockk<HotelApi>()
        every { hotel.timezone() } returns zone
        every { hotel.operationalSettings() } returns
            OperationalSettings(closingTime, Duration.ofHours(1), Duration.ofMinutes(10), 90)
        return CardPreAuthorizationsStep(
            billing,
            hotel,
            Clock.fixed(now, ZoneOffset.UTC),
            CardPreAuthorizationsProperties(horizon),
        )
    }

    private fun run(step: CardPreAuthorizationsStep): EndOfDayStepOutcome =
        step.execute(
            EndOfDayStepContext(EndOfDayRunId(UuidV7.generate()), date) { k, r, m -> raised += Triple(k, r, m) },
        )

    @Test
    fun `without a caution to point out the step is not applicable and raises nothing`() {
        run(step(Instant.parse("2026-12-02T12:00:00Z"))) shouldBe EndOfDayStepOutcome.NOT_APPLICABLE

        raised.shouldBeEmpty()
    }

    @Test
    fun `the window goes from now to the due time of the next close plus the horizon`() {
        val now = Instant.parse("2026-12-02T12:00:00Z")

        run(step(now))

        fromSlots shouldBe listOf(now)
        toSlots shouldBe listOf(nextDue.plus(Duration.ofDays(1)))
    }

    @Test
    fun `the window follows the closing time of the hotel and a zero horizon ends at the due time`() {
        val now = Instant.parse("2026-12-02T12:00:00Z")

        run(step(now, horizon = Duration.ZERO, closingTime = LocalTime.of(23, 30)))

        // Fechamento às 23:30 vence no próprio dia seguinte à data (03/12 23:30 -03:00).
        toSlots shouldBe listOf(Instant.parse("2026-12-04T02:30:00Z"))
    }

    @Test
    fun `a late close still looks ahead of now by the horizon instead of an empty window`() {
        val now = nextDue.plus(Duration.ofHours(5))

        run(step(now))

        fromSlots shouldBe listOf(now)
        toSlots shouldBe listOf(now.plus(Duration.ofDays(1)))
    }

    @Test
    fun `the bounds go to both readings as they are, from inclusive and to exclusive`() {
        val now = Instant.parse("2026-12-02T12:00:00Z")
        val billing = mockk<BillingApi>()
        val seen = mutableListOf<Pair<Instant, Instant>>()
        every { billing.cardPreAuthorizationsExpiring(any(), any()) } answers {
            seen += firstArg<Instant>() to secondArg<Instant>()
            emptyList()
        }
        every { billing.cardAuthorizationRequestsExpiring(any(), any()) } answers {
            seen += firstArg<Instant>() to secondArg<Instant>()
            emptyList()
        }
        val hotel = mockk<HotelApi>()
        every { hotel.timezone() } returns zone
        every { hotel.operationalSettings() } returns
            OperationalSettings(LocalTime.of(3, 0), Duration.ofHours(1), Duration.ofMinutes(10), 90)

        CardPreAuthorizationsStep(
            billing,
            hotel,
            Clock.fixed(now, ZoneOffset.UTC),
            CardPreAuthorizationsProperties(Duration.ZERO),
        ).execute(EndOfDayStepContext(EndOfDayRunId(UuidV7.generate()), date) { _, _, _ -> })

        seen shouldBe listOf(now to nextDue, now to nextDue)
    }

    @Test
    fun `an expired manual caution is skipped and the kinds follow the situation of the integrated ones`() {
        val now = Instant.parse("2026-12-02T12:00:00Z")
        val expired = manual(CardPreAuthorizationStatus.EXPIRED)
        val active = manual(CardPreAuthorizationStatus.ACTIVE)
        val tef = integrated(CardMode.TEF, CardAuthorizationRequestStatus.AUTHORIZED)
        val holding = integrated(CardMode.SMART_POS, CardAuthorizationRequestStatus.EXPIRED)

        run(step(now, manual = listOf(expired, active), integrated = listOf(tef, holding))) shouldBe
            EndOfDayStepOutcome.DONE

        raised.map { it.first to it.second } shouldBe
            listOf(
                "CARD_PRE_AUTHORIZATION_EXPIRING" to active.id.toString(),
                "CARD_AUTHORIZATION_EXPIRING" to tef.id.toString(),
                "CARD_AUTHORIZATION_EXPIRED_HOLDING" to holding.id.toString(),
            )
    }

    @Test
    fun `a reading that reaches the cut raises one truncation issue with the limit only`() {
        val now = Instant.parse("2026-12-02T12:00:00Z")
        val many = List(1000) { integrated(CardMode.TEF, CardAuthorizationRequestStatus.AUTHORIZED) }

        run(step(now, integrated = many)) shouldBe EndOfDayStepOutcome.DONE

        raised.size shouldBe 1001
        raised.last() shouldBe
            Triple(
                "CARD_AUTHORIZATIONS_TRUNCATED",
                null,
                "CARD_AUTHORIZATIONS_TRUNCATED: leitura cortada no limite de 1000",
            )
    }

    @Test
    fun `a reading below the cut raises no truncation issue`() {
        val many = List(999) { integrated(CardMode.TEF, CardAuthorizationRequestStatus.AUTHORIZED) }

        run(step(Instant.parse("2026-12-02T12:00:00Z"), integrated = many))

        raised.size shouldBe 999
        raised.none { it.first == "CARD_AUTHORIZATIONS_TRUNCATED" } shouldBe true
    }

    private fun manual(status: CardPreAuthorizationStatus) =
        CardPreAuthorizationSummary(
            CardPreAuthorizationId(UuidV7.generate()),
            folio,
            status,
            Money.of("10.00"),
            Money.ZERO,
            Money.of("10.00"),
            Instant.parse("2026-12-03T10:00:00Z"),
        )

    private fun integrated(
        mode: CardMode,
        status: CardAuthorizationRequestStatus,
    ) = IntegratedDepositExpiry(
        CardAuthorizationRequestId(UuidV7.generate()),
        folio,
        mode,
        status,
        Instant.parse("2026-12-03T10:00:00Z"),
    )
}
