package com.zeny.hotel.endofday

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zeny.hotel.endofday.application.EndOfDayStepRegistry
import com.zeny.hotel.endofday.domain.RunStatus
import com.zeny.hotel.endofday.domain.StepSlot
import com.zeny.hotel.endofday.infrastructure.EndOfDayMetrics
import com.zeny.hotel.endofday.infrastructure.EndOfDayRunRepository
import com.zeny.hotel.hotel.CurrentHotelProfile
import com.zeny.hotel.hotel.HotelApi
import io.kotest.matchers.doubles.shouldBeNaN
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.QueryTimeoutException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/** Bordas do "sem dado" das métricas do fechamento (M7 E13, D1), além de [EndOfDayMetricsHotelMissingTest]. */
class EndOfDayMetricsHotelMissingEdgeTest {
    private val date = LocalDate.of(2030, 1, 10)
    private val registry = mockk<EndOfDayStepRegistry> { every { slots } returns listOf(StepSlot("only", 1)) }
    private val runs =
        mockk<EndOfDayRunRepository> {
            every { countByStatus(RunStatus.FAILED) } returns 1
            every { findByBusinessDate(date) } returns null
        }
    private val hotel = mockk<HotelApi>()
    private val clock = Clock.fixed(Instant.parse("2030-01-10T00:00:00Z"), ZoneOffset.UTC)
    private val binder = EndOfDayMetrics(hotel, runs, registry, clock)
    private val meters = SimpleMeterRegistry().also { binder.bindTo(it) }

    private fun failedRuns() = meters.get("zeny.endofday.runs.failed").gauge().value()

    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(EndOfDayMetrics::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list
    }

    @Test
    fun `IllegalStateException com o perfil presente registra um WARN com a classe e sem a mensagem`() {
        every { hotel.currentBusinessDate() } throws IllegalStateException("estado inválido password=x 5432")
        every { hotel.profile() } returns mockk<CurrentHotelProfile>()

        val events = logged { binder.refresh() }

        events.map { it.level } shouldBe listOf(Level.WARN)
        events.single().formattedMessage shouldContain "IllegalStateException"
        events.single().formattedMessage shouldNotContain "password"
        events.single().formattedMessage shouldNotContain "5432"
        events.single().throwableProxy shouldBe null
        failedRuns().shouldBeNaN()
    }

    @Test
    fun `outra classe de exceção nem consulta o perfil do hotel`() {
        every { hotel.currentBusinessDate() } throws QueryTimeoutException("statement timeout")

        logged { binder.refresh() }

        verify(exactly = 0) { hotel.profile() }
    }

    @Test
    fun `falha com o hotel criado depois de uma leitura boa deixa NaN e a leitura seguinte recupera`() {
        every { hotel.currentBusinessDate() } returns date
        every { hotel.operationalSettings().endOfDayTime } returns LocalTime.MIDNIGHT
        every { hotel.timezone() } returns ZoneOffset.UTC
        binder.refresh()
        failedRuns() shouldBe 1.0

        every { hotel.currentBusinessDate() } throws QueryTimeoutException("statement timeout")
        logged { binder.refresh() }.size shouldBe 1
        failedRuns().shouldBeNaN()

        every { hotel.currentBusinessDate() } returns date
        binder.refresh()
        failedRuns() shouldBe 1.0
    }

    @Test
    fun `hotel ausente depois de uma falha real mantém NaN sem ressuscitar a leitura velha`() {
        every { hotel.currentBusinessDate() } returns date
        every { hotel.operationalSettings().endOfDayTime } returns LocalTime.MIDNIGHT
        every { hotel.timezone() } returns ZoneOffset.UTC
        binder.refresh()

        every { hotel.currentBusinessDate() } throws QueryTimeoutException("statement timeout")
        logged { binder.refresh() }
        failedRuns().shouldBeNaN()

        every { hotel.currentBusinessDate() } throws IllegalStateException("hotel não inicializado")
        every { hotel.profile() } returns null
        logged { binder.refresh() }
        failedRuns().shouldBeNaN()
    }
}
