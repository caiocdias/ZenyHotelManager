package com.zeny.hotel.payments

import com.zeny.hotel.hotel.CurrentHotelProfile
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.payments.application.ParsedStatement
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationAlerts
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationRuns
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.StatementCsvParser
import com.zeny.hotel.payments.application.TransactionSource
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.ReconciliationJob
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * O job diário opcional da conciliação (D10 da E05 do M7): desligado ou antes da hora local não roda; ligado concilia
 * `currentBusinessDate - 1` uma vez por provedor e recupera as datas puladas (até 7 por rodada); com divergência
 * não resolvida alerta quem tem `payments.reconciliation.manage` (provedor, data e contagem, nenhuma referência), sem
 * divergência não alerta, e a leitura que falha alerta e para o provedor; hotel não criado não faz nada nem registra
 * `WARN`. Cada teste usa um provedor só dele, que o `lastJobDate` isola.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class ReconciliationJobTest(
    @Autowired private val job: ReconciliationJob,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val store: ReconciliationStore,
    @Autowired private val alerts: ReconciliationAlerts,
    @Autowired private val properties: PaymentsProperties,
) {
    private val zone = ZoneId.of("America/Sao_Paulo")

    /** O que o teste monta: a data operacional, a hora local, o provedor e a fonte falsa. */
    private inner class Scenario(
        val provider: PaymentProviderCode,
        val businessDate: LocalDate,
        hour: Int = 7,
        enabled: Boolean = true,
        connected: Boolean = true,
        hotelCreated: Boolean = true,
        val source: FakeSource = FakeSource(provider),
    ) {
        private val now: Instant = businessDate.atTime(hour, 0).atZone(zone).toInstant()
        private val hotel =
            mockk<HotelApi> {
                every { timezone() } returns zone
                every { currentBusinessDate() } returns businessDate
                every { profile() } returns if (hotelCreated) mockk<CurrentHotelProfile>() else null
            }
        private val settings =
            properties.copy(
                reconciliation =
                    properties.reconciliation.copy(
                        daily = PaymentsProperties.Reconciliation.Daily(enabled = enabled, time = LocalTime.of(6, 30)),
                    ),
            )
        private val service =
            ReconciliationService(
                store,
                hotel,
                Clock.fixed(now, ZoneId.of("UTC")),
                mockk<AuditContext>(relaxed = true),
                settings,
            )
        val runs =
            ReconciliationRuns(
                service = service,
                store = store,
                providers = PaymentProviders(emptyList(), listOf(source), settings),
                connections =
                    PaymentProviderConnectionSource {
                        if (connected) mockk<PaymentProviderConnection>() else null
                    },
                parser = StatementCsvParser(),
                hotel = hotel,
                authorization = mockk<Authorization>(),
                actor = mockk<CurrentActor>(),
                alerts = alerts,
                audit = mockk<AuditContext>(relaxed = true),
                clock = Clock.fixed(now, ZoneId.of("UTC")),
                properties = settings,
            )

        /** Grava uma execução do job (sem usuário, um dia) para [date], como se o job tivesse rodado. */
        fun previousJobRun(date: LocalDate) {
            service.reconcile(
                UuidV7.generate(),
                ReconciliationRequest(provider, null, date, date),
                ParsedStatement(emptyList(), 0),
                ReconciliationSource.PROVIDER,
                null,
            )
        }
    }

    private class FakeSource(
        override val code: PaymentProviderCode,
        var result: () -> List<ProviderTransaction> = { emptyList() },
    ) : TransactionSource {
        val reads = mutableListOf<Instant>()

        override fun transactions(
            from: Instant,
            to: Instant,
            correlationRef: String,
        ): List<ProviderTransaction> {
            reads += from
            return result()
        }
    }

    private fun lastJobDate(provider: PaymentProviderCode) = store.lastJobDate(provider)

    @Test
    fun `the job is scheduled and locked, and off by default it does nothing`() {
        val method = ReconciliationJob::class.java.getMethod("run")

        AnnotatedElementUtils.hasAnnotation(method, Scheduled::class.java) shouldBe true
        AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java)!!.name shouldBe
            ReconciliationJob.LOCK_NAME
        properties.reconciliation.daily.enabled shouldBe false
        job.run()
    }

    @Test
    fun `off, it does not run`() {
        val s = Scenario(PaymentProviderCode("JOB_OFF"), LocalDate.of(2032, 1, 20), enabled = false)

        s.runs.runDaily()

        s.source.reads.shouldBeEmpty()
        lastJobDate(s.provider) shouldBe null
    }

    @Test
    fun `before the local time it does not run`() {
        val s = Scenario(PaymentProviderCode("JOB_EARLY"), LocalDate.of(2032, 2, 20), hour = 5)

        s.runs.runDaily()

        s.source.reads.shouldBeEmpty()
    }

    @Test
    fun `on it reconciles the day before once, and a second round the same day does nothing`() {
        val s = Scenario(PaymentProviderCode("JOB_ONCE"), LocalDate.of(2032, 3, 20))

        s.runs.runDaily()
        s.runs.runDaily()

        s.source.reads.size shouldBe 1
        lastJobDate(s.provider) shouldBe LocalDate.of(2032, 3, 19)
    }

    @Test
    fun `it recovers the skipped dates, at most 7 per round`() {
        val s = Scenario(PaymentProviderCode("JOB_GAP"), LocalDate.of(2032, 4, 30))
        s.previousJobRun(LocalDate.of(2032, 4, 10))

        s.runs.runDaily()

        s.source.reads.size shouldBe 7
        lastJobDate(s.provider) shouldBe LocalDate.of(2032, 4, 17)

        s.runs.runDaily()

        lastJobDate(s.provider) shouldBe LocalDate.of(2032, 4, 24)
    }

    @Test
    fun `a divergence alerts the holders of the permission, with no reference, and a clean day alerts nobody`() {
        val manager = manager()
        val outsider = iam.createUser()
        val e2e = "E12345678203205191000abcdefghijk"
        val dirty = Scenario(PaymentProviderCode("JOB_DIRTY"), LocalDate.of(2032, 5, 20))
        dirty.source.result = {
            listOf(
                ProviderTransaction(
                    ProviderTransactionKind.PIX,
                    e2e,
                    Money.of("12.00"),
                    LocalDate
                        .of(2032, 5, 19)
                        .atTime(10, 0)
                        .atZone(zone)
                        .toInstant(),
                ),
            )
        }
        val clean = Scenario(PaymentProviderCode("JOB_CLEAN"), LocalDate.of(2032, 5, 20))

        dirty.runs.runDaily()
        clean.runs.runDaily()

        val alert = alertsOf(manager, "JOB_DIRTY").single()
        alert shouldContain "JOB_DIRTY"
        alert shouldContain "2032-05-19"
        alert shouldContain "1"
        alert shouldNotContain e2e
        alertsOf(manager, "JOB_CLEAN").shouldBeEmpty()
        alertsOf(outsider, "JOB_DIRTY").shouldBeEmpty()
    }

    @Test
    fun `a failing read alerts, stores nothing and stops the provider for the round`() {
        val manager = manager()
        val s = Scenario(PaymentProviderCode("JOB_FAIL"), LocalDate.of(2032, 6, 20))
        s.previousJobRun(LocalDate.of(2032, 6, 15))
        s.source.result = { throw PaymentProviderException(ProviderFailure.UNAVAILABLE, null, "transactions") }

        s.runs.runDaily()

        s.source.reads.size shouldBe 1
        lastJobDate(s.provider) shouldBe LocalDate.of(2032, 6, 15)
        alertsOf(manager, "JOB_FAIL").size shouldBe 1
        alertsOf(manager, "JOB_FAIL").single() shouldContain "2032-06-16"
    }

    @Test
    fun `an unexpected failure of a date alerts once and stops the provider for the round`() {
        val manager = manager()
        val s = Scenario(PaymentProviderCode("JOB_BOOM"), LocalDate.of(2032, 9, 20))
        s.previousJobRun(LocalDate.of(2032, 9, 15))
        s.source.result = { error("inesperado") }

        s.runs.runDaily()
        s.runs.runDaily()

        s.source.reads.size shouldBe 2
        lastJobDate(s.provider) shouldBe LocalDate.of(2032, 9, 15)
        alertsOf(manager, "JOB_BOOM").size shouldBe 1
    }

    @Test
    fun `a provider without a connection is skipped without an alert`() {
        val manager = manager()
        val s = Scenario(PaymentProviderCode("JOB_DOWN"), LocalDate.of(2032, 7, 20), connected = false)

        s.runs.runDaily()

        s.source.reads.shouldBeEmpty()
        alertsOf(manager, "JOB_DOWN").shouldBeEmpty()
    }

    @Test
    fun `a hotel not created yet does nothing and logs no WARN`(output: CapturedOutput) {
        val s = Scenario(PaymentProviderCode("JOB_NOHOTEL"), LocalDate.of(2032, 8, 20), hotelCreated = false)

        s.runs.runDaily()

        s.source.reads.shouldBeEmpty()
        output.all
            .lines()
            .filter { "WARN" in it && "Reconciliation" in it }
            .shouldBeEmpty()
    }

    private fun manager(): TestUser =
        iam.createUserWith(
            TestGrant(
                PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE },
                PermissionScope.ALL,
            ),
        )

    private fun alertsOf(
        user: TestUser,
        provider: String,
    ): List<String> =
        jdbc
            .sql(
                "SELECT body FROM notifications.notification WHERE type = 'notifications.integration-failure' " +
                    "AND recipient_id = :user AND body LIKE :provider ORDER BY id",
            ).param("user", user.id.value)
            .param("provider", "%$provider%")
            .query(String::class.java)
            .list()
            .filterNotNull()
}
