package com.zeny.hotel.guests

import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeProperties
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeService
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import com.zeny.hotel.guests.infrastructure.GuestSensitiveDataPurgeJob
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.AuditTrail
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.MeterRegistry
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.HttpMethod.POST
import org.springframework.http.HttpMethod.PUT
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O expurgo dos dados sensíveis da FNRH no `guests` (M8 E16, Task 1): prazo da Q-07 com o relógio controlado, estadia
 * em curso, retenção da FNRH (as duas portas são beans de teste), cadeia de mesclagem, ShedLock, simulação que não
 * escreve nem trava, valor ilegível, corrida com uma gravação nova, trilha e métricas. O banco é compartilhado: cada
 * teste começa sem dado sensível em nenhum perfil, para as contagens serem só as dele.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, PurgePortsTestConfiguration::class)
@Suppress("LargeClass", "LongParameterList") // um cenário por critério de aceite
class GuestSensitiveDataPurgeTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val service: GuestSensitiveDataPurgeService,
    @Autowired private val job: GuestSensitiveDataPurgeJob,
    @Autowired private val clock: MutableClock,
    @Autowired private val stays: ControllableStayHistory,
    @Autowired private val holds: ControllableFnrhHold,
    @Autowired private val registry: MeterRegistry,
    @Autowired private val audit: AuditTrail,
    @Autowired private val transactionManager: PlatformTransactionManager,
) {
    private val guests = GuestsTestSupport(iam)

    @BeforeEach
    fun clean() {
        // O PostgreSQL guarda microssegundos (e arredonda): com o relógio num instante inteiro em µs, o que o teste
        // grava volta igual, e "T + 30 dias" cai exatamente no prazo.
        val sub = clock.instant().nano % NANOS_PER_MICRO
        if (sub != 0) clock.advance(Duration.ofNanos((NANOS_PER_MICRO - sub).toLong()))
        stays.reset()
        holds.reset()
        jdbc
            .sql(
                "UPDATE guests.guest SET sensitive_data = NULL, gender_description = NULL, " +
                    "sensitive_data_recorded_at = NULL " +
                    "WHERE sensitive_data IS NOT NULL OR gender_description IS NOT NULL",
            ).update()
    }

    @Test
    fun `purges after retention and not before`() {
        val id = newGuest()
        stays.checkOut(id, clock.instant())
        val before = row(id)

        clock.advance(Duration.ofDays(29))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 0
        row(id) shouldBe before

        clock.advance(Duration.ofDays(1))
        val result = service.run(SensitiveDataPurgeMode.PURGE)
        result.purged shouldBe 1
        val after = row(id)
        after.sensitiveData.shouldBeNull()
        after.genderDescription.shouldBeNull()
        after.recordedAt.shouldBeNull()
        after.gender shouldBe "OTHER"
        after.version shouldBe before.version + 1
        after.fullName shouldBe before.fullName
    }

    @Test
    fun `in house is held and purged on the next run after check-out`() {
        val id = newGuest()
        stays.inHouse(id)
        clock.advance(Duration.ofDays(31))

        val held = service.run(SensitiveDataPurgeMode.PURGE)
        held.heldInHouse shouldBe 1
        held.purged shouldBe 0
        row(id).sensitiveData.shouldNotBeNull()

        stays.checkOut(id, clock.instant())
        clock.advance(Duration.ofDays(29))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 0
        clock.advance(Duration.ofDays(1))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
        row(id).sensitiveData.shouldBeNull()
    }

    @Test
    fun `blocking fnrh hold holds without cap`() {
        val id = newGuest()
        stays.checkOut(id, clock.instant())
        holds.hold(id, FnrhPurgeHold.BLOCKING)
        clock.advance(Duration.ofDays(400))

        val held = service.run(SensitiveDataPurgeMode.PURGE)
        held.heldFnrhBlocking shouldBe 1
        held.purged shouldBe 0
        row(id).sensitiveData.shouldNotBeNull()

        holds.release(id)
        val purged = service.run(SensitiveDataPurgeMode.PURGE)
        purged.purged shouldBe 1
        purged.purgedPastCap shouldBe 0
    }

    @Test
    fun `capped hold holds until cap then purges and counts past cap`() {
        val id = newGuest()
        stays.checkOut(id, clock.instant())
        holds.hold(id, FnrhPurgeHold.CAPPED)

        clock.advance(Duration.ofDays(30))
        service.run(SensitiveDataPurgeMode.PURGE).heldFnrhCapped shouldBe 1
        clock.advance(Duration.ofDays(29))
        val held = service.run(SensitiveDataPurgeMode.PURGE)
        held.heldFnrhCapped shouldBe 1
        held.purged shouldBe 0
        row(id).sensitiveData.shouldNotBeNull()

        clock.advance(Duration.ofDays(1))
        val purged = service.run(SensitiveDataPurgeMode.PURGE)
        purged.purged shouldBe 1
        purged.purgedPastCap shouldBe 1
        row(id).sensitiveData.shouldBeNull()
    }

    @Test
    fun `recorded after check-out restarts the deadline`() {
        val id = newGuest()
        stays.checkOut(id, clock.instant())
        clock.advance(Duration.ofDays(10))
        putSensitiveData(id, "YELLOW")
        row(id).recordedAt shouldBe now()

        clock.advance(Duration.ofDays(20))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 0
        clock.advance(Duration.ofDays(10))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
    }

    @Test
    fun `profile without stay uses recorded_at or created_at`() {
        val recorded = newGuest()
        val legacy = newGuest()
        val legacyRecent = newGuest()
        val now = clock.instant()
        // Anterior à coluna: sem recorded_at, vale o created_at (há 40 dias, vencido).
        setTimes(legacy, createdAt = now.minus(Duration.ofDays(40)), recordedAt = null)
        // Perfil antigo com o dado regravado há 10 dias: vale o recorded_at (não vencido).
        setTimes(legacyRecent, createdAt = now.minus(Duration.ofDays(100)), recordedAt = now.minus(Duration.ofDays(10)))

        val first = service.run(SensitiveDataPurgeMode.PURGE)
        first.purged shouldBe 1
        first.notDue shouldBe 2
        row(legacy).sensitiveData.shouldBeNull()
        row(legacyRecent).sensitiveData.shouldNotBeNull()

        clock.advance(Duration.ofDays(20))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
        row(legacyRecent).sensitiveData.shouldBeNull()
        row(recorded).sensitiveData.shouldNotBeNull()
        clock.advance(Duration.ofDays(10))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
        row(recorded).sensitiveData.shouldBeNull()
    }

    @Test
    fun `resending the same gender description does not restart the deadline`() {
        val name = guests.uniqueName()
        val email = guests.uniqueEmail()
        val profile = profile(name, email, "Pessoa agênero")
        val id =
            UUID.fromString(
                guests.createGuest(guests.createBody(profile = profile, documents = emptyList()))["id"].asString(),
            )
        val recorded = row(id).recordedAt.shouldNotBeNull()

        clock.advance(Duration.ofDays(10))
        val same = profile + ("phone" to "+55 21 91234-5678")
        iam
            .call(PUT, "/api/v1/guests/$id", iam.asAdmin(), same, ifMatch = guests.etagOf("/api/v1/guests/$id"))
            .also { it.status shouldBe 200 }
        row(id).recordedAt shouldBe recorded

        val different = profile + ("genderDescription" to "Outra descrição")
        iam
            .call(PUT, "/api/v1/guests/$id", iam.asAdmin(), different, ifMatch = guests.etagOf("/api/v1/guests/$id"))
            .also { it.status shouldBe 200 }
        row(id).recordedAt shouldBe now()
    }

    @Test
    fun `merged chain is passed whole to the ports and absorbed data is purged`() {
        val survivor = newGuest()
        val absorbed = newGuest()
        iam
            .call(
                POST,
                "/api/v1/guests/$survivor/merge",
                iam.asAdmin(),
                mapOf("mergedGuestId" to absorbed, "takeFromMerged" to emptyList<String>()),
                ifMatch = guests.etagOf("/api/v1/guests/$survivor"),
            ).also { it.status shouldBe 200 }
        row(absorbed).status shouldBe "MERGED"
        row(absorbed).sensitiveData.shouldNotBeNull()
        stays.reset()

        clock.advance(Duration.ofDays(30))
        val result = service.run(SensitiveDataPurgeMode.PURGE)

        result.purged shouldBe 1
        stays.calls.map { it.guestIds.toSet() } shouldContainExactlyInAnyOrder
            listOf(setOf(GuestId(survivor), GuestId(absorbed)))
        listOf(survivor, absorbed).forEach { id ->
            row(id).sensitiveData.shouldBeNull()
            row(id).genderDescription.shouldBeNull()
        }
        row(absorbed).status shouldBe "MERGED"
    }

    @Test
    fun `rerun changes nothing`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(30))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
        val after = row(id)

        val again = service.run(SensitiveDataPurgeMode.PURGE)

        again.purged shouldBe 0
        again.failed shouldBe 0
        row(id) shouldBe after
    }

    @Test
    fun `runs once under ShedLock`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(30))
        val runsBefore = auditCount("guests.sensitive-data-purge.run")
        stays.blockFirstCall()
        val executor: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit { job.run() }
            stays.entered.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true

            job.run() // outra instância: a trava está com a primeira, volta sem executar

            stays.calls.size shouldBe 1
            stays.release.countDown()
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } finally {
            stays.release.countDown()
            executor.shutdownNow()
        }
        stays.calls.size shouldBe 1
        auditCount("guests.sensitive-data-purge.run") - runsBefore shouldBe 1
        row(id).sensitiveData.shouldBeNull()
        val method = GuestSensitiveDataPurgeJob::class.java.getMethod("run")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.guests.sensitive-data-purge.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.guests.sensitive-data-purge.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "guests-sensitive-data-purge"
        lock.lockAtMostFor shouldBe "PT1H"
    }

    @Test
    fun `simulate never writes nor locks`() {
        val id = newGuest()
        val purgeable = newGuest()
        val held = newGuest()
        stays.inHouse(held)
        clock.advance(Duration.ofDays(30))
        val before = listOf(id, purgeable, held).associateWith { row(it) }
        val auditBefore = listOf(id, purgeable, held).associateWith { auditRowsOf(it) }
        val lockedByOthers = CopyOnWriteArrayList<Boolean>()
        stays.onCall = { ids -> lockedByOthers += ids.any { canLockNoWait(it.value).not() } }

        val result = service.run(SensitiveDataPurgeMode.SIMULATE)

        result.mode shouldBe SensitiveDataPurgeMode.SIMULATE
        result.purged shouldBe 2
        result.heldInHouse shouldBe 1
        stays.calls.size shouldBe 3
        stays.calls.all { !it.forUpdate } shouldBe true
        lockedByOthers shouldBe listOf(false, false, false)
        listOf(id, purgeable, held).forEach {
            row(it) shouldBe before.getValue(it)
            auditRowsOf(it) shouldBe auditBefore.getValue(it)
        }
    }

    @Test
    fun `off does nothing`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(60))
        val before = row(id)
        val auditBefore = auditCount("guests.sensitive-data-purge.run")

        val result = service.run(SensitiveDataPurgeMode.OFF)

        result.purged + result.notDue + result.failed shouldBe 0
        stays.calls.shouldBeEmpty()
        val offJob =
            GuestSensitiveDataPurgeJob(
                service,
                GuestSensitiveDataPurgeProperties(mode = SensitiveDataPurgeMode.OFF),
                audit,
                clock,
                transactionManager,
            )
        offJob.purgeNow().shouldBeNull()
        row(id) shouldBe before
        auditCount("guests.sensitive-data-purge.run") shouldBe auditBefore
    }

    @Test
    fun `unreadable ciphertext is purged without decrypting`() {
        val id = newGuest()
        jdbc
            .sql(
                "UPDATE guests.guest SET sensitive_data = 'v1:retired-key:not-decryptable', " +
                    "gender_description = 'v1:retired-key:not-decryptable' WHERE id = :id",
            ).param("id", id)
            .update()
        clock.advance(Duration.ofDays(30))

        val result = service.run(SensitiveDataPurgeMode.PURGE)

        result.failed shouldBe 0
        result.purged shouldBe 1
        row(id).sensitiveData.shouldBeNull()
        row(id).genderDescription.shouldBeNull()
    }

    @Test
    fun `value rewritten after cutoff by another transaction is reread per holder and survives`() {
        val a = newGuest()
        val b = newGuest()
        val (first, second) = listOf(a, b).sortedBy { it.toString() }
        clock.advance(Duration.ofDays(30))
        // Na mesma thread e transação do expurgo (não é concorrência real; essa está no teste do testador):
        // enquanto o primeiro titular é processado, o segundo é regravado, e a referência é relida por titular
        // dentro da transação.
        stays.onCall = { ids ->
            if (GuestId(first) in ids) {
                jdbc
                    .sql(
                        "UPDATE guests.guest SET sensitive_data = 'v1:k:newvalue', " +
                            "sensitive_data_recorded_at = :now WHERE id = :id",
                    ).param("now", clock.instant().atOffset(ZoneOffset.UTC))
                    .param("id", second)
                    .update()
            }
        }

        val result = service.run(SensitiveDataPurgeMode.PURGE)

        result.purged shouldBe 1
        result.notDue shouldBe 1
        row(first).sensitiveData.shouldBeNull()
        row(second).sensitiveData shouldBe "v1:k:newvalue"
    }

    @Test
    fun `anonymize clears recorded_at`() {
        val id = newGuest()
        row(id).recordedAt.shouldNotBeNull()

        iam.call(POST, "/api/v1/guests/$id/anonymize", iam.asAdmin()).also { it.status shouldBe 200 }

        val after = row(id)
        after.recordedAt.shouldBeNull()
        after.sensitiveData.shouldBeNull()
    }

    @Test
    fun `audit has counts and no personal data`() {
        val id = newGuest()
        stays.inHouse(newGuest())
        clock.advance(Duration.ofDays(30))
        val before = auditCount("guests.sensitive-data-purge.run")

        val result = job.purgeNow().shouldNotBeNull()

        result.purged shouldBe 1
        auditCount("guests.sensitive-data-purge.run") - before shouldBe 1
        val entry =
            jdbc
                .sql(
                    "SELECT user_id, entity_type, entity_id, CAST(after_state AS text) AS after_state " +
                        "FROM audit.audit_entry WHERE action = 'guests.sensitive-data-purge.run' " +
                        "ORDER BY occurred_at DESC, id DESC LIMIT 1",
                ).query { rs, _ ->
                    listOf(rs.getObject("user_id"), rs.getString("entity_id"), rs.getString("after_state"))
                }.single()
        entry[0].shouldBeNull()
        entry[1].shouldBeNull()
        val state = entry[2] as String
        state shouldNotContain id.toString()
        state shouldNotContain "BROWN"
        state shouldNotContain "agênero"
        state shouldNotContain row(id).fullName
        listOf("\"mode\"", "\"purged\"", "\"notDue\"", "\"heldInHouse\"", "\"purgedPastCap\"", "\"failed\"").forEach {
            state.contains(it) shouldBe true
        }
        state.contains("\"purged\": 1") shouldBe true
    }

    @Test
    fun `metrics report held by reason and past cap`() {
        val inHouse = newGuest()
        val blocking = newGuest()
        val capped = newGuest()
        val pastCap = newGuest()
        stays.inHouse(inHouse)
        holds.hold(blocking, FnrhPurgeHold.BLOCKING)
        holds.hold(capped, FnrhPurgeHold.CAPPED)
        holds.hold(pastCap, FnrhPurgeHold.CAPPED)
        clock.advance(Duration.ofDays(30))
        job.purgeNow()
        gauge("in_house") shouldBe 1.0
        gauge("fnrh_blocking") shouldBe 1.0
        gauge("fnrh_capped") shouldBe 2.0
        pastCapGauge() shouldBe 0.0

        // Só o `pastCap` continua com a retenção CAPPED; o `capped` perde a dele e é expurgado dentro do prazo.
        holds.release(capped)
        clock.advance(Duration.ofDays(30))
        job.purgeNow()
        gauge("in_house") shouldBe 1.0
        gauge("fnrh_blocking") shouldBe 1.0
        gauge("fnrh_capped") shouldBe 0.0
        pastCapGauge() shouldBe 1.0
    }

    // --- Apoio -----------------------------------------------------------------------------------------------

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun newGuest(): UUID =
        UUID.fromString(
            guests
                .createGuest(
                    guests.createBody(
                        profile = profile(guests.uniqueName(), guests.uniqueEmail(), "Pessoa agênero"),
                        documents = emptyList(),
                        sensitiveData = mapOf("raceColor" to "BROWN", "disability" to null),
                    ),
                )["id"]
                .asString(),
        )

    private fun profile(
        name: String,
        email: String,
        description: String,
    ): Map<String, Any?> =
        guests.profileBody(
            fullName = name,
            email = email,
            extra = mapOf("gender" to "OTHER", "genderDescription" to description),
        )

    private fun putSensitiveData(
        id: UUID,
        raceColor: String,
    ) {
        iam
            .call(PUT, "/api/v1/guests/$id/sensitive-data", iam.asAdmin(), mapOf("raceColor" to raceColor))
            .also { it.status shouldBe 200 }
    }

    private fun setTimes(
        id: UUID,
        createdAt: Instant,
        recordedAt: Instant?,
    ) {
        jdbc
            .sql("UPDATE guests.guest SET created_at = :created, sensitive_data_recorded_at = :recorded WHERE id = :id")
            .param("created", createdAt.atOffset(ZoneOffset.UTC))
            .param("recorded", recordedAt?.atOffset(ZoneOffset.UTC), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
            .param("id", id)
            .update()
    }

    private data class Row(
        val status: String,
        val fullName: String,
        val gender: String?,
        val sensitiveData: String?,
        val genderDescription: String?,
        val recordedAt: Instant?,
        val version: Long,
        val updatedAt: Instant,
    )

    private fun row(id: UUID): Row =
        jdbc
            .sql(
                "SELECT status, full_name, gender, sensitive_data, gender_description, sensitive_data_recorded_at, " +
                    "version, updated_at FROM guests.guest WHERE id = :id",
            ).param("id", id)
            .query { rs, _ ->
                Row(
                    rs.getString("status"),
                    rs.getString("full_name"),
                    rs.getString("gender"),
                    rs.getString("sensitive_data"),
                    rs.getString("gender_description"),
                    rs.getObject("sensitive_data_recorded_at", OffsetDateTime::class.java)?.toInstant(),
                    rs.getLong("version"),
                    rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                )
            }.single()

    private fun auditCount(action: String): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action")
            .param("action", action)
            .query(Int::class.java)
            .single()

    private fun auditRowsOf(id: UUID): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE entity_id = :id")
            .param("id", id.toString())
            .query(Int::class.java)
            .single()

    /** Tenta travar a linha sem esperar, em outra conexão: `false` se o expurgo a travou. */
    private fun canLockNoWait(id: UUID): Boolean =
        runCatching {
            jdbc
                .sql(
                    "SELECT id FROM guests.guest WHERE id = :id FOR UPDATE NOWAIT",
                ).param("id", id)
                .query(UUID::class.java)
                .list()
        }.isSuccess

    private fun gauge(reason: String): Double =
        registry
            .get("zeny.guests.sensitive-data.purge.held")
            .tag("reason", reason)
            .gauge()
            .value()

    private fun pastCapGauge(): Double = registry.get("zeny.guests.sensitive-data.purge.past-cap").gauge().value()

    private companion object {
        const val WAIT_SECONDS = 20L
        const val NANOS_PER_MICRO = 1_000
    }
}

/** A porta de estadia dos testes: o que cada perfil tem de estadia, o registro das chamadas e ganchos de sincronia. */
class ControllableStayHistory : GuestStayHistory {
    class Call(
        val guestIds: List<GuestId>,
        val forUpdate: Boolean,
    )

    private val statuses = java.util.concurrent.ConcurrentHashMap<GuestId, GuestStayStatus>()
    val calls = CopyOnWriteArrayList<Call>()

    @Volatile var onCall: ((List<GuestId>) -> Unit)? = null
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)

    @Volatile private var blockFirst = false

    fun checkOut(
        id: UUID,
        at: Instant,
    ) {
        statuses[GuestId(id)] = GuestStayStatus(inHouse = false, lastCheckOutAt = at)
    }

    fun inHouse(id: UUID) {
        statuses[GuestId(id)] = GuestStayStatus(inHouse = true, lastCheckOutAt = null)
    }

    fun blockFirstCall() {
        blockFirst = true
    }

    fun reset() {
        statuses.clear()
        calls.clear()
        onCall = null
        blockFirst = false
    }

    override fun stayStatus(
        guestIds: List<GuestId>,
        forUpdate: Boolean,
    ): GuestStayStatus {
        calls += Call(guestIds, forUpdate)
        onCall?.invoke(guestIds)
        if (blockFirst) {
            blockFirst = false
            entered.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        val found = guestIds.mapNotNull(statuses::get)
        return GuestStayStatus(found.any { it.inHouse }, found.mapNotNull { it.lastCheckOutAt }.maxOrNull())
    }

    private companion object {
        const val WAIT_SECONDS = 20L
    }
}

/** A porta da FNRH dos testes: a retenção de cada perfil. */
class ControllableFnrhHold : GuestFnrhPurgeHold {
    private val holds = java.util.concurrent.ConcurrentHashMap<GuestId, FnrhPurgeHold>()

    fun hold(
        id: UUID,
        hold: FnrhPurgeHold,
    ) {
        holds[GuestId(id)] = hold
    }

    fun release(id: UUID) {
        holds.remove(GuestId(id))
    }

    fun reset() = holds.clear()

    override fun hold(guestIds: List<GuestId>): FnrhPurgeHold? {
        val found = guestIds.mapNotNull(holds::get)
        return if (FnrhPurgeHold.BLOCKING in found) FnrhPurgeHold.BLOCKING else found.firstOrNull()
    }
}

@TestConfiguration(proxyBeanMethods = false)
class PurgePortsTestConfiguration {
    @Bean
    fun controllableStayHistory(): ControllableStayHistory = ControllableStayHistory()

    @Bean
    fun controllableFnrhHold(): ControllableFnrhHold = ControllableFnrhHold()
}
