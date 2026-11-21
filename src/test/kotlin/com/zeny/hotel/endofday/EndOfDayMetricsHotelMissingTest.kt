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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.doubles.shouldBeNaN
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.QueryTimeoutException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * As métricas do fechamento antes de o hotel existir (M7 E13, D1): hotel ainda não criado é "sem dado", sem log e com
 * os gauges em `NaN`; qualquer outra falha da leitura, inclusive a da própria consulta do perfil, continua `WARN` só
 * com a classe da exceção.
 */
class EndOfDayMetricsHotelMissingTest {
    private val date = LocalDate.of(2030, 1, 10)
    private val registry = mockk<EndOfDayStepRegistry> { every { slots } returns listOf(StepSlot("only", 1)) }
    private val runs =
        mockk<EndOfDayRunRepository> {
            every { countByStatus(RunStatus.FAILED) } returns 1
            every { findByBusinessDate(date) } returns null
        }
    private val hotel = mockk<HotelApi>()
    private val binder = EndOfDayMetrics(hotel, runs, registry, Clock.fixed(DUE_AT, ZoneOffset.UTC))
    private val meters = SimpleMeterRegistry().also { binder.bindTo(it) }

    private fun failedRuns() = meters.get("zeny.endofday.runs.failed").gauge().value()

    private fun overdue() = meters.get("zeny.endofday.overdue.seconds").gauge().value()

    private fun hotelReadable() {
        every { hotel.currentBusinessDate() } returns date
        every { hotel.operationalSettings().endOfDayTime } returns LocalTime.MIDNIGHT
        every { hotel.timezone() } returns ZoneOffset.UTC
    }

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
    fun `hotel ainda não criado não registra WARN e deixa NaN`() {
        every { hotel.currentBusinessDate() } throws IllegalStateException("hotel não inicializado")
        every { hotel.profile() } returns null

        val events = logged { binder.refresh() }

        events.shouldBeEmpty()
        failedRuns().shouldBeNaN()
        overdue().shouldBeNaN()
    }

    @Test
    fun `primeira leitura depois de o hotel existir preenche os gauges`() {
        every { hotel.currentBusinessDate() } throws IllegalStateException("hotel não inicializado") andThen date
        every { hotel.profile() } returns null andThen mockk<CurrentHotelProfile>()
        every { hotel.operationalSettings().endOfDayTime } returns LocalTime.MIDNIGHT
        every { hotel.timezone() } returns ZoneOffset.UTC

        logged { binder.refresh() }.shouldBeEmpty()
        failedRuns().shouldBeNaN()

        logged { binder.refresh() }.shouldBeEmpty()
        failedRuns() shouldBe 1.0
        overdue() shouldBe 0.0
    }

    @Test
    fun `falha de banco com o hotel criado registra um WARN com a classe e sem a mensagem`() {
        every { hotel.currentBusinessDate() } throws
            DataAccessResourceFailureException("connection refused to db:5432 password=x")
        every { hotel.profile() } returns mockk<CurrentHotelProfile>()

        val events = logged { binder.refresh() }

        events.map { it.level } shouldBe listOf(Level.WARN)
        events.single().formattedMessage shouldContain "DataAccessResourceFailureException"
        events.single().formattedMessage shouldNotContain "password"
        events.single().formattedMessage shouldNotContain "5432"
        events.single().throwableProxy shouldBe null
        failedRuns().shouldBeNaN()
        overdue().shouldBeNaN()
    }

    @Test
    fun `hotel criado e não configurado com a leitura em timeout registra um WARN com a classe e sem a mensagem`() {
        every { hotel.currentBusinessDate() } throws QueryTimeoutException("statement timeout on db:5432 password=x")
        every { hotel.profile() } returns null

        val events = logged { binder.refresh() }

        events.map { it.level } shouldBe listOf(Level.WARN)
        events.single().formattedMessage shouldContain "QueryTimeoutException"
        events.single().formattedMessage shouldNotContain "password"
        events.single().throwableProxy shouldBe null
        failedRuns().shouldBeNaN()
        overdue().shouldBeNaN()
    }

    @Test
    fun `falha da própria consulta do perfil registra um WARN com a classe e sem a mensagem`() {
        every { hotel.currentBusinessDate() } throws IllegalStateException("hotel não inicializado")
        every { hotel.profile() } throws DataAccessResourceFailureException("connection refused to db:5432 password=x")

        val events = logged { binder.refresh() }

        events.map { it.level } shouldBe listOf(Level.WARN)
        events.single().formattedMessage shouldContain "DataAccessResourceFailureException"
        events.single().formattedMessage shouldNotContain "password"
        events.single().throwableProxy shouldBe null
        failedRuns().shouldBeNaN()
    }

    @Test
    fun `hotel que sumiu depois de uma leitura boa mantém a leitura anterior sem log`() {
        hotelReadable()
        binder.refresh()
        failedRuns() shouldBe 1.0

        every { hotel.currentBusinessDate() } throws IllegalStateException("hotel não inicializado")
        every { hotel.profile() } returns null

        logged { binder.refresh() }.shouldBeEmpty()
        failedRuns() shouldBe 1.0
    }

    private companion object {
        val DUE_AT: Instant = Instant.parse("2030-01-10T00:00:00Z")
    }
}
