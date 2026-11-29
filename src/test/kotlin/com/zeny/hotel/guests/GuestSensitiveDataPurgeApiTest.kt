package com.zeny.hotel.guests

import com.zeny.hotel.guests.GuestsTestSupport.Companion.definition
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeProperties
import com.zeny.hotel.guests.infrastructure.GuestSensitiveDataPurgeJob
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID

/**
 * A simulação do expurgo dos dados sensíveis pela API (M8 E16, D-E16-8): `GET /guests/sensitive-data-purge/simulation`
 * sob a permissão própria, só com contagens, sem escrever no perfil, auditada com o usuário e sem alimentar as métricas
 * do job agendado.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, PurgePortsTestConfiguration::class)
@Suppress("LongParameterList")
class GuestSensitiveDataPurgeApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val stays: ControllableStayHistory,
    @Autowired private val holds: ControllableFnrhHold,
    @Autowired private val job: GuestSensitiveDataPurgeJob,
    @Autowired private val properties: GuestSensitiveDataPurgeProperties,
    @Autowired private val registry: MeterRegistry,
) {
    private val guests = GuestsTestSupport(iam)
    private val simulate = TestGrant(definition(GuestsPermissions.SENSITIVE_DATA_PURGE_SIMULATE), ALL)

    @BeforeEach
    fun clean() {
        // O PostgreSQL guarda microssegundos (e arredonda): com o relógio num instante inteiro em µs, "T + 30 dias" cai
        // exatamente no prazo.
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
    fun `simulation requires permission`(): Unit =
        with(iam) {
            val other = createUserWith(TestGrant(definition(GuestsPermissions.PROFILES_MANAGE), ALL))
            call(GET, PATH, asTestUser(other)).problem(403, "PERMISSION_DENIED")
        }

    @Test
    fun `simulation returns counts without writing and audits`(): Unit =
        with(iam) {
            val user = createUserWith(simulate)
            val due = newGuest()
            val inHouse = newGuest()
            val blocking = newGuest()
            stays.inHouse(inHouse)
            holds.hold(blocking, FnrhPurgeHold.BLOCKING)
            clock.advance(Duration.ofDays(30))
            val before = listOf(due, inHouse, blocking).associateWith { row(it) }
            val auditBefore = auditCount()

            val body = call(GET, PATH, asTestUser(user)).ok()

            body["configuredMode"].asString() shouldBe properties.mode.name
            body["retentionDays"].asInt() shouldBe 30
            body["fnrhHoldCapDays"].asInt() shouldBe 30
            body["wouldPurge"].asInt() shouldBe 1
            body["heldInHouse"].asInt() shouldBe 1
            body["heldFnrhBlocking"].asInt() shouldBe 1
            body["heldFnrhCapped"].asInt() shouldBe 0
            body["wouldPurgePastCap"].asInt() shouldBe 0
            body["notDue"].asInt() shouldBe 0
            body["asOf"].isNull shouldBe false
            listOf(due, inHouse, blocking).forEach { row(it) shouldBe before.getValue(it) }
            body.toString() shouldNotContain due.toString()

            auditCount() - auditBefore shouldBe 1
            val entry =
                jdbc
                    .sql(
                        "SELECT user_id, entity_id, CAST(after_state AS text) AS s FROM audit.audit_entry " +
                            "WHERE action = 'guests.sensitive-data-purge.simulate' " +
                            "ORDER BY occurred_at DESC, id DESC LIMIT 1",
                    ).query { rs, _ -> Triple(rs.getObject("user_id"), rs.getString("entity_id"), rs.getString("s")) }
                    .single()
            entry.first.toString() shouldBe user.id.value.toString()
            entry.second shouldBe null
            listOf(due, inHouse, blocking).forEach { entry.third shouldNotContain it.toString() }
            entry.third.contains("\"mode\": \"SIMULATE\"") shouldBe true
            entry.third.contains("\"purged\": 1") shouldBe true
        }

    @Test
    fun `simulation does not move the job gauges`(): Unit =
        with(iam) {
            val user = createUserWith(simulate)
            val first = newGuest()
            val second = newGuest()
            stays.inHouse(first)
            holds.hold(second, FnrhPurgeHold.BLOCKING)
            clock.advance(Duration.ofDays(30))
            job.purgeNow()
            heldGauge("in_house") shouldBe 1.0
            heldGauge("fnrh_blocking") shouldBe 1.0

            // O estado muda, mas só o job agendado alimenta as métricas, nunca a simulação pela API.
            holds.release(second)
            stays.inHouse(second)
            val body = call(GET, PATH, asTestUser(user)).ok()
            body["heldInHouse"].asInt() shouldBe 2
            body["heldFnrhBlocking"].asInt() shouldBe 0

            heldGauge("in_house") shouldBe 1.0
            heldGauge("fnrh_blocking") shouldBe 1.0
            job.purgeNow()
            heldGauge("in_house") shouldBe 2.0
            heldGauge("fnrh_blocking") shouldBe 0.0
        }

    private fun heldGauge(reason: String): Double =
        registry
            .get("zeny.guests.sensitive-data.purge.held")
            .tag("reason", reason)
            .gauge()
            .value()

    private fun newGuest(): UUID =
        UUID.fromString(
            guests
                .createGuest(
                    guests.createBody(
                        profile =
                            guests.profileBody(
                                fullName = guests.uniqueName(),
                                email = guests.uniqueEmail(),
                                extra = mapOf("gender" to "OTHER", "genderDescription" to "Pessoa agênero"),
                            ),
                        documents = emptyList(),
                        sensitiveData = mapOf("raceColor" to "BROWN", "disability" to null),
                    ),
                )["id"]
                .asString(),
        )

    private fun row(id: UUID): List<Any?> =
        jdbc
            .sql(
                "SELECT sensitive_data, gender_description, sensitive_data_recorded_at, version, updated_at " +
                    "FROM guests.guest WHERE id = :id",
            ).param("id", id)
            .query { rs, _ -> (1..5).map { rs.getObject(it) } }
            .single()

    private fun auditCount(): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = 'guests.sensitive-data-purge.simulate'")
            .query(Int::class.java)
            .single()

    private companion object {
        const val NANOS_PER_MICRO = 1_000
        const val PATH = "/api/v1/guests/sensitive-data-purge/simulation"
    }
}
