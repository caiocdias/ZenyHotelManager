package com.zeny.hotel.endofday

import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.endofday.domain.EndOfDaySchedule
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.rooms.RoomId
import com.zeny.hotel.rooms.RoomStatusSource
import com.zeny.hotel.rooms.RoomsApi
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.EndOfDayIntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.sql.Types
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A etapa `card-pre-authorizations` (600) com o motor real (M7 E28, D1 a D6): aponta, como pendência, a caução manual a
 * vencer, a integrada a vencer e a Smart POS vencida que ainda segura valor, e avisa agrupado por tipo; nunca leva dado
 * do cartão; `NOT_APPLICABLE` sem caução a apontar; a retomada não repete as pendências. O banco isolado é
 * compartilhado: cada teste confere só as pendências das próprias cauções e deixa tudo fora da janela ao terminar.
 */
@EndOfDayIntegrationTest
@Import(CardPreAuthorizationsStepTestConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os apoios do contexto e os apoios dos cenários
class CardPreAuthorizationsStepTest(
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val context: ApplicationContext,
    @Autowired private val hotel: HotelApi,
    @Autowired private val clock: Clock,
    @Autowired private val rooms: RoomsApi,
    @Autowired private val roomsProbe: RoomsMarkProbe,
    @Autowired private val readProbe: CardExpiryReadProbe,
    @Autowired private val iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val reservations = ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc)

    /** O que o teste criou e [settleFixtures] tira da janela. */
    private val manual = mutableListOf<Pair<UUID, UUID>>()
    private val integrated = mutableListOf<UUID>()

    @Test
    fun `it raises one issue per caution to point out, with the kind, reference and message, and ends DONE`() {
        val follower = follower()
        val date = hotel.currentBusinessDate()
        val window = window(date)
        val folio = billing.openFolio()
        val manualId = registerManual(folio, window.from.plus(HOUR))
        val tefValidUntil = window.from.plus(TWO_HOURS)
        val tefId = deposit(folio, "TEF", "AUTHORIZED", tefValidUntil)
        val holdingId = deposit(folio, "SMART_POS", "AUTHORIZED", PAST)
        // fora do que a etapa aponta
        registerManual(folio, window.to.plus(HOUR))
        deposit(folio, "TEF", "AUTHORIZED", window.to.plus(HOUR))
        deposit(folio, "TEF", "AUTHORIZED", PAST)
        deposit(folio, "SMART_POS", "AUTHORIZED", PAST, releaseRequested = true)
        deposit(folio, "TEF", "PENDING", null)
        val run = closeKeepingFixtures()
        try {
            val raised = issues(run)

            raised shouldContainExactlyInAnyOrder
                listOf(
                    Triple(
                        "CARD_PRE_AUTHORIZATION_EXPIRING",
                        manualId.toString(),
                        "CARD_PRE_AUTHORIZATION_EXPIRING: conta $folio, MANUAL, ACTIVE, validade ${window.from.plus(
                            HOUR,
                        )}",
                    ),
                    Triple(
                        "CARD_AUTHORIZATION_EXPIRING",
                        tefId.toString(),
                        "CARD_AUTHORIZATION_EXPIRING: conta $folio, TEF, AUTHORIZED, validade $tefValidUntil",
                    ),
                    Triple(
                        "CARD_AUTHORIZATION_EXPIRED_HOLDING",
                        holdingId.toString(),
                        "CARD_AUTHORIZATION_EXPIRED_HOLDING: conta $folio, SMART_POS, EXPIRED, validade $PAST",
                    ),
                )
            stepOf(run) shouldBe ("COMPLETED" to "DONE")
            // O aviso agrupa por tipo: uma pendência leva a referência; com as de outros testes, a contagem.
            val byKind = allIssues(run).groupBy { it.first }
            val notices = noticesOf(follower)
            notices.map { it.first }.toSet() shouldBe setOf(titleOf(date))
            // O aviso lista também pendências de outras etapas deixadas por outros testes: só as CARD_.
            notices.map { it.second }.filter { it.startsWith("CARD_") } shouldContainExactlyInAnyOrder
                byKind.map { (kind, all) ->
                    if (all.size == 1) "$kind: ${all.single().second}" else "$kind: ${all.size} pendência(s)"
                }
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `no message or notice carries the card data of an approved caution`() {
        val follower = follower()
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        registerManual(folio, window.from.plus(HOUR))
        deposit(folio, "TEF", "AUTHORIZED", window.from.plus(TWO_HOURS))
        deposit(folio, "SMART_POS", "AUTHORIZED", PAST)
        val run = closeKeepingFixtures()
        try {
            issues(run).size shouldBe 3
            val text =
                allIssues(run).joinToString("\n") { "${it.first}|${it.second}|${it.third}" } +
                    noticesOf(follower).joinToString("\n") { "${it.first}|${it.second}" }
            listOf("AUT778", "VISA", "4242", "POS-1", "NSU", "NTEF", "PAYSMART").forEach { text shouldNotContain it }
            nsusOf(requests).forEach { text shouldNotContain it }
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `without a caution to point out the step is not applicable and raises nothing`() {
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        registerManual(folio, window.to.plus(HOUR))
        deposit(folio, "TEF", "AUTHORIZED", PAST)
        deposit(folio, "SMART_POS", "AUTHORIZED", window.to.plus(HOUR))
        val run = closeKeepingFixtures()
        try {
            // Com cauções de outros testes na janela a etapa termina DONE; a daqui nunca é apontada.
            issues(run).shouldBeEmpty()
            stepOf(run) shouldBe ("COMPLETED" to if (allIssues(run).isEmpty()) "NOT_APPLICABLE" else "DONE")
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `a failure in a later step and the resume do not raise the issues of the step again`() {
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        val manualId = registerManual(folio, window.from.plus(HOUR))
        val tefId = deposit(folio, "TEF", "AUTHORIZED", window.from.plus(TWO_HOURS))
        val room = occupiedCleanRoom()
        roomsProbe.beforeMarkDirty { _, id -> if (id == room) error("Falha forçada pelo teste") }
        val run = closeKeepingFixtures()
        try {
            runStatus(run) shouldBe "FAILED"
            stepOf(run) shouldBe ("COMPLETED" to "DONE")
            issues(run).map { it.second }.toSet() shouldBe setOf(manualId.toString(), tefId.toString())
            issues(run).size shouldBe 2

            roomsProbe.reset()
            EndOfDayTestRuns.settle(context)

            runStatus(run) shouldBe "COMPLETED"
            issues(run).map { it.second }.toSet() shouldBe setOf(manualId.toString(), tefId.toString())
            issues(run).size shouldBe 2
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `a failure in the step after raising undoes its issues and the resume raises one per caution`() {
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        val manualId = registerManual(folio, window.from.plus(HOUR))
        val tefId = deposit(folio, "TEF", "AUTHORIZED", window.from.plus(TWO_HOURS))
        readProbe.arm()
        val run = closeKeepingFixtures()
        try {
            runStatus(run) shouldBe "FAILED"
            stepOf(run).first shouldBe "FAILED"
            issues(run).shouldBeEmpty()

            readProbe.disarm()
            EndOfDayTestRuns.settle(context)

            runStatus(run) shouldBe "COMPLETED"
            stepOf(run) shouldBe ("COMPLETED" to "DONE")
            issues(run).map { it.second } shouldContainExactlyInAnyOrder listOf(manualId.toString(), tefId.toString())
        } finally {
            readProbe.disarm()
            settleFixtures()
        }
    }

    @Test
    fun `captured, released, declined and pending cautions inside the window are never pointed out`() {
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        val inside = window.from.plus(TWO_HOURS)
        val live = deposit(folio, "TEF", "AUTHORIZED", inside)
        deposit(folio, "TEF", "CAPTURED", inside)
        deposit(folio, "SMART_POS", "CAPTURED", inside)
        deposit(folio, "TEF", "RELEASED", inside)
        deposit(folio, "SMART_POS", "RELEASED", inside)
        deposit(folio, "TEF", "DECLINED", null)
        deposit(folio, "SMART_POS", "PENDING", null)
        val releasedManual = registerManual(folio, window.from.plus(HOUR))
        with(billing) {
            call(POST, "/api/v1/folios/$folio/card-pre-authorizations/$releasedManual/release", admin).expect(200)
        }
        val run = closeKeepingFixtures()
        try {
            issues(run).map { it.second } shouldBe listOf(live.toString())
            stepOf(run) shouldBe ("COMPLETED" to "DONE")
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `a stuck TEF authorization long expired does not push a live one out and is not pointed out`() {
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        repeat(STUCK) { deposit(folio, "TEF", "AUTHORIZED", PAST.plusSeconds(it.toLong())) }
        val live = deposit(folio, "TEF", "AUTHORIZED", window.from.plus(TWO_HOURS))
        val run = closeKeepingFixtures()
        try {
            issues(run).map { it.second } shouldBe listOf(live.toString())
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `an issue carries only ids, codes and instants with the full card data in every caution`() {
        val follower = follower()
        val window = window(hotel.currentBusinessDate())
        val folio = billing.openFolio()
        registerManual(folio, window.from.plus(HOUR))
        deposit(folio, "TEF", "AUTHORIZED", window.from.plus(TWO_HOURS))
        deposit(folio, "SMART_POS", "AUTHORIZED", window.from.plus(TWO_HOURS))
        val run = closeKeepingFixtures()
        try {
            val mine = issues(run)
            mine.size shouldBe 3
            val shape = Regex("^[A-Z_]+: conta [0-9a-f-]{36}, (MANUAL|TEF|SMART_POS), [A-Z_]+, validade \\S+Z$")
            mine.forEach { (kind, reference, message) ->
                (shape.matches(message)) shouldBe true
                kind shouldBe message.substringBefore(":")
                UUID.fromString(reference)
            }
            val text = noticesOf(follower).joinToString("\n") { "${it.first}|${it.second}" }
            listOf("AUT778", "VISA", "4242", "POS-1", "NTEF", "PAYSMART", "300").forEach { text shouldNotContain it }
        } finally {
            settleFixtures()
        }
    }

    @Test
    fun `the run of a date points out what expires in the first hours of the date after the next one`() {
        val date = hotel.currentBusinessDate()
        val window = window(date)
        // O fechamento de D+1 roda às 03:00 de D+2 e cobre dali; a de D tem de cobrir a madrugada de D+2 antes dele.
        val early =
            date
                .plusDays(2)
                .atStartOfDay(hotel.timezone())
                .toInstant()
                .plus(HOUR)
        check(early > window.from && early < window.to) { "Madrugada fora da janela: $early" }
        val folio = billing.openFolio()
        val manualId = registerManual(folio, early)
        val tefId = deposit(folio, "TEF", "AUTHORIZED", early)
        val run = closeKeepingFixtures()
        try {
            issues(run).map { it.second } shouldContainExactlyInAnyOrder listOf(manualId.toString(), tefId.toString())
        } finally {
            settleFixtures()
        }
    }

    // --- Apoio ------------------------------------------------------------------------------------------------

    private data class Window(
        val from: Instant,
        val to: Instant,
    )

    /** A janela da D2 com o horizonte padrão de um dia: de agora ao vencimento do próximo fechamento, mais um dia. */
    private fun window(date: java.time.LocalDate): Window {
        val from = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val nextDue =
            EndOfDaySchedule.dueAt(date.plusDays(1), hotel.operationalSettings().endOfDayTime, hotel.timezone())
        val to = maxOf(nextDue, from).plus(Duration.ofDays(1))
        check(to > from.plus(Duration.ofHours(4)) && to < from.plus(Duration.ofDays(60))) {
            "Janela fora do esperado: $from..$to"
        }
        return Window(from, to)
    }

    private fun closeKeepingFixtures(): EndOfDayRunId = EndOfDayTestRuns.closeCurrentDate(context)

    /** Fecha o que sobrou e tira as cauções do teste da janela, para os demais testes do banco isolado. */
    private fun settleFixtures() {
        try {
            EndOfDayTestRuns.settle(context)
        } finally {
            manual.forEach { (folio, id) ->
                runCatching {
                    with(billing) {
                        call(POST, "/api/v1/folios/$folio/card-pre-authorizations/$id/release", admin).expect(200)
                    }
                }
            }
            integrated.forEach {
                jdbc
                    .sql(
                        "UPDATE payments.card_authorization SET valid_until = :far " +
                            "WHERE id = :id AND valid_until IS NOT NULL",
                    ).param("far", FAR.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("id", it)
                    .update()
            }
            manual.clear()
            requests.clear()
            integrated.clear()
        }
    }

    private fun follower(): TestUser =
        iam.createUserWith(
            TestGrant(EndOfDayPermissions.permissions.single { it.code == EndOfDayPermissions.RUNS_READ }, ALL),
        )

    private fun titleOf(date: java.time.LocalDate) =
        "Pendência no fechamento de ${date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"))}"

    private fun noticesOf(user: TestUser): List<Pair<String, String>> =
        jdbc
            .sql(
                "SELECT title, body FROM notifications.notification " +
                    "WHERE type = 'notifications.end-of-day-pending' AND recipient_id = :id ORDER BY id",
            ).param("id", user.id.value)
            .query { rs, _ -> rs.getString("title") to rs.getString("body") }
            .list()

    /** As pendências da etapa só das cauções deste teste (o banco isolado traz as de outros testes). */
    private fun issues(run: EndOfDayRunId): List<Triple<String, String, String>> {
        val mine = manual.map { it.second.toString() }.toSet() + requests.map { it.toString() }
        return allIssues(run).filter { it.second in mine }
    }

    private fun allIssues(run: EndOfDayRunId): List<Triple<String, String, String>> =
        jdbc
            .sql(
                "SELECT kind, reference, message FROM endofday.run_issue WHERE run_id = :id " +
                    "AND step_name = 'card-pre-authorizations' AND kind LIKE 'CARD\\_%'",
            ).param("id", run.value)
            .query { rs, _ -> Triple(rs.getString("kind"), rs.getString("reference"), rs.getString("message")) }
            .list()

    private fun stepOf(run: EndOfDayRunId): Pair<String, String?> =
        jdbc
            .sql("SELECT status, result FROM endofday.run_step WHERE run_id = :id AND name = 'card-pre-authorizations'")
            .param("id", run.value)
            .query { rs, _ -> rs.getString("status") to rs.getString("result") }
            .single()

    private fun runStatus(run: EndOfDayRunId): String =
        jdbc
            .sql("SELECT status FROM endofday.run WHERE id = :id")
            .param("id", run.value)
            .query(String::class.java)
            .single()

    private fun registerManual(
        folio: UUID,
        expiresAt: Instant,
    ): UUID {
        val id =
            with(billing) {
                call(
                    POST,
                    "/api/v1/folios/$folio/card-pre-authorizations",
                    admin,
                    mapOf(
                        "amount" to "300.00",
                        "expiresAt" to expiresAt.truncatedTo(ChronoUnit.SECONDS).toString(),
                        "authorizationCode" to "AUT778",
                        "cardBrand" to "VISA",
                        "cardLast4" to "4242",
                    ),
                ).expect(201)["id"].asString()
            }.let(UUID::fromString)
        manual += folio to id
        return id
    }

    private fun occupiedCleanRoom(): RoomId {
        val type = reservations.inventory.rooms.createRoomType()
        val room = RoomId(reservations.inventory.rooms.createRoom(type))
        rooms.markClean(room, false, RoomStatusSource.MANUAL)
        rooms.markOccupied(room, 1, RoomStatusSource.CHECK_IN)
        return room
    }

    private fun nsusOf(requestIds: List<UUID>): List<String> =
        requestIds.flatMap { request ->
            jdbc
                .sql(
                    "SELECT a.nsu, a.provider_payment_id FROM payments.card_authorization a " +
                        "JOIN billing.card_authorization_request r ON r.card_authorization_id = a.id WHERE r.id = :id",
                ).param("id", request)
                .query { rs, _ -> listOfNotNull(rs.getString("nsu"), rs.getString("provider_payment_id")) }
                .list()
                .flatten()
        }

    /** O pedido de caução (e a pré-autorização do `payments` dele); devolve o id do pedido. */
    @Suppress("LongParameterList", "LongMethod") // uma coluna por parâmetro
    private fun deposit(
        folio: UUID,
        mode: String,
        status: String,
        validUntil: Instant?,
        releaseRequested: Boolean = false,
    ): UUID {
        val authorization = UuidV7.generate()
        val approved = validUntil != null
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, nsu, provider_payment_id, captured_amount,
                    released_amount, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, :mode, :status,
                    now() + interval '15 minutes', :validUntil, :terminal, :nsu, :providerPayment, :captured, :released, now(),
                    now(), 0)
                """.trimIndent(),
            ).param("id", authorization)
            .param("mode", mode)
            .param("status", status)
            .param("captured", if (status == "CAPTURED") java.math.BigDecimal("10.00") else java.math.BigDecimal.ZERO)
            .param("released", if (status == "RELEASED") java.math.BigDecimal("10.00") else java.math.BigDecimal.ZERO)
            .param("validUntil", validUntil?.atOffset(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
            .param("terminal", if (approved) "POS-1" else null, Types.VARCHAR)
            .param("nsu", if (approved && mode == "TEF") "NTEF" + letters() else null, Types.VARCHAR)
            .param(
                "providerPayment",
                if (approved &&
                    mode == "SMART_POS"
                ) {
                    "PAYSMART" + letters()
                } else {
                    null
                },
                Types.VARCHAR,
            ).update()
        if (mode == "SMART_POS") {
            providerRequest(authorization, "START_TERMINAL_AUTHORIZATION")
            jdbc
                .sql(
                    """
                    INSERT INTO payments.terminal_authorization (authorization_id, terminal_alias, terminal_ref,
                        next_check_at, checks, created_at)
                    VALUES (:authorization, 'POS-1', 'PAX_A910__SMARTPOS1234567890', now(), 0, now())
                    """.trimIndent(),
                ).param("authorization", authorization)
                .update()
        }
        if (releaseRequested) providerRequest(authorization, "CANCEL_TERMINAL_AUTHORIZATION")
        val request = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO billing.card_authorization_request (id, folio_id, card_authorization_id, amount,
                    requested_by, requested_at)
                VALUES (:id, :folio, :authorization, 10.00, :by, now())
                """.trimIndent(),
            ).param("id", request)
            .param("folio", folio)
            .param("authorization", authorization)
            .param("by", UuidV7.generate())
            .update()
        integrated += authorization
        requests += request
        return request
    }

    private fun providerRequest(
        authorization: UUID,
        operation: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO payments.provider_request (id, operation, provider, card_authorization_id,
                    idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at,
                    version)
                VALUES (:id, :operation, 'FAKE_PSP', :authorization, :reference, 'PENDING', 0,
                    now(), false, now(), now(), 0)
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("operation", operation)
            .param("authorization", authorization)
            .param("reference", (1..REFERENCE_LETTERS).map { ('a'..'z').random() }.joinToString(""))
            .update()
    }

    private fun letters(): String = (1..LETTERS).map { ('A'..'Z').random() }.joinToString("")

    private val requests = mutableListOf<UUID>()

    private companion object {
        val HOUR: Duration = Duration.ofHours(1)
        val TWO_HOURS: Duration = Duration.ofHours(2)
        const val LETTERS = 10
        const val STUCK = 5
        const val REFERENCE_LETTERS = 32
        val PAST: Instant = Instant.parse("2000-01-01T00:00:00Z")
        val FAR: Instant = Instant.parse("2100-01-01T00:00:00Z")
    }
}
