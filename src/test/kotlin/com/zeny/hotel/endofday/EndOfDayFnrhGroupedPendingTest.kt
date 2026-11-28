package com.zeny.hotel.endofday

import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.reporting.EndOfDayPendingItem
import com.zeny.hotel.reporting.EndOfDayPendingSeed
import com.zeny.hotel.reporting.ReportingPermissions
import com.zeny.hotel.reservations.ReservationsTestSupport
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.EndOfDayIntegrationTest
import com.zeny.hotel.testsupport.FnrhTestConfiguration
import com.zeny.hotel.testsupport.enableFnrh
import com.zeny.hotel.testsupport.resetFnrhSettings
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * As pendências FNRH do fechamento real (M8 E19): com a integração desligada (a semente), as submissões
 * `PENDING`/`FAILED`/`INVALID` viram uma pendência só, de referência estável e detalhe só com contagens; ligada, uma
 * por submissão. O relatório `GET /api/v1/reports/end-of-day-pending` lista cada submissão nos fechamentos. O banco é
 * compartilhado: o detalhe esperado vem da contagem lida logo antes de cada fechamento, e as asserções filtram pelas
 * próprias referências. Ligar a FNRH usa o `FnrhTestServer` (WireMock), sem rede real, e a semente volta no `finally`.
 */
@EndOfDayIntegrationTest
@Import(EndOfDayRealStepsTestConfiguration::class, FnrhTestConfiguration::class)
@Suppress("LongParameterList") // os apoios do contexto
class EndOfDayFnrhGroupedPendingTest(
    @Autowired hotel: HotelApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val context: ApplicationContext,
    @Autowired private val iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) {
    private val seeds = EndOfDayPendingSeed(iam, ReservationsTestSupport(iam, mockMvc, jsonMapper, jdbc), jdbc, hotel)
    private val grouped = EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE

    @Test
    @Suppress("LongMethod") // os três fechamentos em ordem
    fun `not configured raises one grouped issue per closing and configured raises one per submission`() {
        val reader =
            iam.createUserWith(
                TestGrant(EndOfDayPermissions.permissions.single { it.code == EndOfDayPermissions.RUNS_READ }, ALL),
                TestGrant(
                    ReportingPermissions.permissions.single { it.code == ReportingPermissions.PENDING_READ },
                    ALL,
                ),
            )
        val seeded = listOf(seeds.seed(), seeds.seed())
        val reservations = seeded.map { it.reservationId }
        val codes = seeded.map { it.reservationCode }
        jdbc.resetFnrhSettings()
        try {
            repeat(2) { day ->
                val expected = expectedDetail()
                val noticesBefore = fnrhNotices(reader.id.value).size
                val run = EndOfDayTestRuns.closeCurrentDate(context)

                val mine = fnrhIssues(run)
                mine.filter { it.first == "$grouped" } shouldHaveSize 1
                mine.single { it.first == "$grouped" }.second shouldBe "FNRH_SUBMISSION_PENDING: $expected"
                mine.none { it.first in reservations.map(UUID::toString) } shouldBe true
                val notices = fnrhNotices(reader.id.value).drop(noticesBefore)
                notices shouldHaveSize 1
                notices.single() shouldBe "FNRH_SUBMISSION_PENDING: FNRH sem integração configurada"
                notices.single() shouldNotContain "$grouped"
                (notices + mine.map { it.second }).joinToString("|").let { text ->
                    reservations.forEach { text shouldNotContain "$it" }
                    codes.forEach { text shouldNotContain it }
                }
                listedReservations(reader) shouldContainAll reservations
                if (day == 0) EndOfDayTestRuns.settle(context)
            }

            iam.enableFnrh()
            val run = EndOfDayTestRuns.closeCurrentDate(context)
            val mine = fnrhIssues(run)
            mine.none { it.first == "$grouped" } shouldBe true
            reservations.forEach { id ->
                // O cadastro automático da reserva também está PENDING: uma pendência por submissão, nenhuma agrupada.
                val messages = mine.filter { it.first == "$id" }.map { it.second }
                messages shouldContain "FNRH_SUBMISSION_PENDING: FNRH UPDATE_RESERVATION FAILED"
                messages shouldHaveSize pendingSubmissionsOf(id)
            }
            listedReservations(reader) shouldContainAll reservations
        } finally {
            jdbc.resetFnrhSettings()
            EndOfDayTestRuns.settle(context)
        }
    }

    private fun pendingSubmissionsOf(reservation: UUID): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM fnrh.report_submissions WHERE reservation_id = :id " +
                    "AND status IN ('PENDING', 'FAILED', 'INVALID')",
            ).param("id", reservation)
            .query(Int::class.java)
            .single()

    private fun expectedDetail(): String {
        val counts =
            jdbc
                .sql(
                    "SELECT status, count(*) AS n FROM fnrh.report_submissions " +
                        "WHERE status IN ('PENDING', 'FAILED', 'INVALID') GROUP BY status",
                ).query { rs, _ -> rs.getString("status") to rs.getInt("n") }
                .list()
                .toMap()
        val parts = listOf("PENDING", "FAILED", "INVALID").filter { (counts[it] ?: 0) > 0 }.map { "$it ${counts[it]}" }
        return "FNRH sem integração configurada: ${counts.values.sum()} submissões (${parts.joinToString()})"
    }

    /** As pendências FNRH da execução como (referência, mensagem). */
    private fun fnrhIssues(run: EndOfDayRunId): List<Pair<String, String>> =
        jdbc
            .sql(
                "SELECT reference, message FROM endofday.run_issue WHERE run_id = :id " +
                    "AND step_name = 'end-of-day-pending' AND kind = 'FNRH_SUBMISSION_PENDING'",
            ).param("id", run.value)
            .query { rs, _ -> rs.getString("reference") to rs.getString("message") }
            .list()

    private fun fnrhNotices(userId: UUID): List<String> =
        jdbc
            .sql(
                "SELECT body FROM notifications.notification WHERE type = 'notifications.end-of-day-pending' " +
                    "AND recipient_id = :id AND body LIKE 'FNRH_SUBMISSION_PENDING:%' ORDER BY id",
            ).param("id", userId)
            .query(String::class.java)
            .list()
            .filterNotNull()

    private fun listedReservations(reader: com.zeny.hotel.iam.TestUser): Set<UUID> =
        iam
            .json(iam.call(GET, "/api/v1/reports/end-of-day-pending", iam.asTestUser(reader)))["fnrhSubmissions"]
            .values()
            .map { UUID.fromString(it["reservationId"].asString()) }
            .toSet()
}
