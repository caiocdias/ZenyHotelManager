package com.zeny.hotel.guests

import com.zeny.hotel.guests.GuestsTestSupport.Companion.definition
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeService
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.RoleTemplate
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.http.HttpMethod.PUT
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Ataques do testador ao expurgo dos dados sensíveis da FNRH (M8 E16): autorização da simulação (sem
 * autenticação, token de agente de impressão, escopo), prazo no microssegundo, titular que falha sem parar os outros
 * nem vazar dado no log, trava das linhas vista de outra conexão (o expurgo trava, a simulação não) e um
 * `PUT /sensitive-data` de verdade em outra transação enquanto o expurgo segura a linha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, PurgePortsTestConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList")
class GuestSensitiveDataPurgeAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val service: GuestSensitiveDataPurgeService,
    @Autowired private val clock: MutableClock,
    @Autowired private val stays: ControllableStayHistory,
    @Autowired private val holds: ControllableFnrhHold,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
) {
    private val guests = GuestsTestSupport(iam)
    private val executor: ExecutorService = Executors.newFixedThreadPool(2)

    @BeforeEach
    fun clean() {
        val sub = clock.instant().nano % NANOS_PER_MICRO
        if (sub != 0) clock.advance(Duration.ofNanos((NANOS_PER_MICRO - sub).toLong()))
        stays.reset()
        holds.reset()
        // Como as outras classes do expurgo: as contagens globais só valem sem dado sensível de outros testes.
        jdbc
            .sql(
                "UPDATE guests.guest SET sensitive_data = NULL, gender_description = NULL, " +
                    "sensitive_data_recorded_at = NULL " +
                    "WHERE sensitive_data IS NOT NULL OR gender_description IS NOT NULL",
            ).update()
    }

    @AfterEach
    fun stop() {
        executor.shutdownNow()
    }

    // --- Autorização da simulação -------------------------------------------------------------------------

    @Test
    fun `simulation without authentication is 401 and audits nothing`() {
        val before = auditCount()
        send(GET, PATH, null).status shouldBe 401
        auditCount() shouldBe before
    }

    @Test
    fun `a print agent token cannot simulate`() {
        val created =
            iam.call(POST, "/api/v1/print-agents", iam.asAdmin(), mapOf("name" to "Agente ${UUID.randomUUID()}"))
        val json = jsonMapper.readTree(created.contentAsString)
        val token = json["token"].asString()
        val before = auditCount()

        val response = send(GET, PATH, "Bearer $token")

        withClue(response.contentAsString) { response.status shouldBeIn listOf(401, 403) }
        response.contentAsString shouldNotContain "wouldPurge"
        auditCount() shouldBe before
    }

    @Test
    fun `simulate permission admits only the ALL scope and is suggested only to the manager`() {
        val permission = definition(GuestsPermissions.SENSITIVE_DATA_PURGE_SIMULATE)
        permission.scopes shouldBe setOf(PermissionScope.ALL)
        permission.templates.keys shouldContainExactly setOf(RoleTemplate.MANAGER)
    }

    // --- Prazo --------------------------------------------------------------------------------------------

    @Test
    fun `one microsecond before the deadline nothing is purged`() {
        val id = newGuest()
        stays.checkOut(id, clock.instant())
        clock.advance(Duration.ofDays(30).minusNanos(NANOS_PER_MICRO.toLong()))

        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 0
        sensitiveData(id).shouldNotBeNull()

        clock.advance(Duration.ofNanos(NANOS_PER_MICRO.toLong()))
        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1
        sensitiveData(id).shouldBeNull()
    }

    @Test
    fun `a later check-out than the recorded data moves the deadline`() {
        val id = newGuest()
        // Dado gravado agora; check-out dez dias depois: o prazo conta do check-out.
        stays.checkOut(id, clock.instant().plus(Duration.ofDays(10)))
        clock.advance(Duration.ofDays(39))

        val result = service.run(SensitiveDataPurgeMode.PURGE)

        result.purged shouldBe 0
        result.notDue shouldBe 1
        sensitiveData(id).shouldNotBeNull()
    }

    // --- Falha de um titular ------------------------------------------------------------------------------

    @Test
    fun `a failing holder is counted, keeps its data, does not stop the others and leaks nothing to the log`(
        output: CapturedOutput,
    ) {
        val a = newGuest()
        val b = newGuest()
        val (first, second) = listOf(a, b).sortedBy { it.toString() }
        clock.advance(Duration.ofDays(30))
        stays.onCall = { ids -> check(GuestId(first) !in ids) { "falha de teste com $first" } }

        val result = service.run(SensitiveDataPurgeMode.PURGE)

        result.failed shouldBe 1
        result.purged shouldBe 1
        sensitiveData(first).shouldNotBeNull()
        sensitiveData(second).shouldBeNull()
        output.all shouldNotContain first.toString()
        output.all shouldNotContain second.toString()
    }

    // --- Trava das linhas, vista de outra conexão ---------------------------------------------------------

    @Test
    fun `purge holds the row lock while it consults the ports`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(30))
        val lockable = CopyOnWriteArrayList<Boolean>()
        stays.onCall = { ids -> if (GuestId(id) in ids) lockable += canLockNoWaitElsewhere(id) }

        service.run(SensitiveDataPurgeMode.PURGE).purged shouldBe 1

        lockable shouldContainExactly listOf(false)
    }

    @Test
    fun `simulate holds no row lock seen from another connection`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(30))
        val lockable = CopyOnWriteArrayList<Boolean>()
        stays.onCall = { ids -> if (GuestId(id) in ids) lockable += canLockNoWaitElsewhere(id) }

        service.run(SensitiveDataPurgeMode.SIMULATE).purged shouldBe 1

        lockable shouldContainExactly listOf(true)
        sensitiveData(id).shouldNotBeNull()
    }

    // --- Corrida real com o PUT /sensitive-data -----------------------------------------------------------

    @Test
    fun `a sensitive-data PUT racing the purge is either rejected or its value survives`() {
        val id = newGuest()
        clock.advance(Duration.ofDays(30))
        var put: Future<MockHttpServletResponse>? = null
        stays.onCall = { ids ->
            if (GuestId(id) in ids && put == null) {
                put =
                    executor.submit<MockHttpServletResponse> {
                        iam.call(PUT, "/api/v1/guests/$id/sensitive-data", iam.asAdmin(), mapOf("raceColor" to "BLACK"))
                    }
                // O PUT em outra transação tenta gravar enquanto o expurgo segura a linha; não espera ele terminar.
                runCatching { put!!.get(PUT_HEAD_START_MILLIS, TimeUnit.MILLISECONDS) }
                    .exceptionOrNull()
                    ?.let { it::class shouldBe TimeoutException::class }
            }
        }

        service.run(SensitiveDataPurgeMode.PURGE)
        val response = put.shouldNotBeNull().get(WAIT_SECONDS, TimeUnit.SECONDS)

        withClue("PUT ${response.status}: ${response.contentAsString}") {
            if (response.status == 200) {
                sensitiveData(id).shouldNotBeNull()
                recordedAt(id).shouldNotBeNull()
            } else {
                response.status shouldBeIn listOf(409, 412)
            }
        }
    }

    // --- Apoio --------------------------------------------------------------------------------------------

    private fun send(
        method: HttpMethod,
        path: String,
        authorization: String?,
    ): MockHttpServletResponse =
        mockMvc
            .request(method, path) {
                if (authorization != null) header(HttpHeaders.AUTHORIZATION, authorization)
            }.andReturn()
            .response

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

    private fun sensitiveData(id: UUID): String? =
        jdbc
            .sql("SELECT sensitive_data FROM guests.guest WHERE id = :id")
            .param("id", id)
            .query(String::class.java)
            .optional()
            .orElse(null)

    private fun recordedAt(id: UUID): Any? =
        jdbc
            .sql("SELECT sensitive_data_recorded_at FROM guests.guest WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.getObject(1) }
            .list()
            .firstOrNull()

    private fun auditCount(): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = 'guests.sensitive-data-purge.simulate'")
            .query(Int::class.java)
            .single()

    /** Tenta travar a linha sem esperar **em outra thread** (outra conexão, fora da transação do expurgo). */
    private fun canLockNoWaitElsewhere(id: UUID): Boolean =
        executor
            .submit<Boolean> {
                runCatching {
                    jdbc
                        .sql("SELECT id FROM guests.guest WHERE id = :id FOR UPDATE NOWAIT")
                        .param("id", id)
                        .query(UUID::class.java)
                        .list()
                }.isSuccess
            }.get(WAIT_SECONDS, TimeUnit.SECONDS)

    private companion object {
        const val PATH = "/api/v1/guests/sensitive-data-purge/simulation"
        const val NANOS_PER_MICRO = 1_000
        const val WAIT_SECONDS = 30L
        const val PUT_HEAD_START_MILLIS = 1_500L
    }
}
