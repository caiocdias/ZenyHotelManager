package com.zeny.hotel.reporting

import com.zeny.hotel.reporting.application.DailyStatisticsService
import com.zeny.hotel.reporting.application.DayReportsArchive
import com.zeny.hotel.reporting.application.EndOfDayPendingService
import com.zeny.hotel.reporting.application.OpenCashierShiftRow
import com.zeny.hotel.reporting.application.OpenFolioBalanceRow
import com.zeny.hotel.reporting.application.PendingFnrhSubmissionRow
import com.zeny.hotel.reporting.application.ReportingApiService
import com.zeny.hotel.reporting.application.UnallocatedReceiptRequestRow
import com.zeny.hotel.reporting.application.UnallocatedRefundRequestRow
import com.zeny.hotel.shared.Authorization
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * O agrupamento das submissões FNRH em `ReportingApi.endOfDayPendingItems()` (M8 E19): com a integração desligada, um
 * único item de referência estável e detalhe só com números e status; ligada, um item por submissão. Os outros tipos
 * não mudam nos dois casos.
 */
class EndOfDayFnrhGroupingTest {
    private val queries = PendingQueries()
    private val api =
        ReportingApiService(
            mockk<DailyStatisticsService>(),
            mockk<DayReportsArchive>(),
            EndOfDayPendingService(queries, mockk<Authorization>()),
            queries,
            mockk<PlatformTransactionManager>(),
        )

    private val reservations = List(4) { UUID.randomUUID() }

    @Test
    fun `not configured integration groups every pending submission into one item with counts by status`() {
        queries.submissions = fourSubmissions()
        queries.fnrhIntegrationConfigured = false

        val fnrh = api.endOfDayPendingItems().filter { it.kind == EndOfDayPendingKind.FNRH_SUBMISSION_PENDING }

        fnrh shouldContainExactly
            listOf(
                EndOfDayPendingItem(
                    EndOfDayPendingKind.FNRH_SUBMISSION_PENDING,
                    EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE,
                    "FNRH sem integração configurada: 4 submissões (PENDING 3, FAILED 1)",
                ),
            )
        fnrh.single().detail.let { text ->
            reservations.forEach { text shouldNotContain "$it" }
            text shouldNotContain "R-"
        }
    }

    @Test
    fun `not configured detail lists the statuses in the fixed order and omits the zero ones`() {
        queries.submissions =
            listOf(row("INVALID", reservations[0]), row("FAILED", reservations[1]), row("INVALID", reservations[2]))

        api.endOfDayPendingItems().single { it.kind == EndOfDayPendingKind.FNRH_SUBMISSION_PENDING }.detail shouldBe
            "FNRH sem integração configurada: 3 submissões (FAILED 1, INVALID 2)"
    }

    @Test
    fun `configured integration keeps one item per submission`() {
        queries.submissions = fourSubmissions()
        queries.fnrhIntegrationConfigured = true

        val fnrh = api.endOfDayPendingItems().filter { it.kind == EndOfDayPendingKind.FNRH_SUBMISSION_PENDING }

        fnrh shouldHaveSize 4
        fnrh.map { it.reference } shouldContainExactly reservations
        fnrh.map { it.detail } shouldContainExactly
            listOf(
                "FNRH UPDATE_RESERVATION PENDING",
                "FNRH UPDATE_RESERVATION PENDING",
                "FNRH UPDATE_RESERVATION PENDING",
                "FNRH UPDATE_RESERVATION FAILED",
            )
    }

    @Test
    fun `not configured with no fnrh submissions yields no fnrh item`() {
        queries.submissions = emptyList()
        queries.fnrhIntegrationConfigured = false

        api.endOfDayPendingItems().filter { it.kind == EndOfDayPendingKind.FNRH_SUBMISSION_PENDING }.shouldBeEmpty()
    }

    @Test
    fun `the other kinds are the same with the integration on or off and keep their order`() {
        queries.submissions = fourSubmissions()
        queries.fnrhIntegrationConfigured = false
        val off = api.endOfDayPendingItems()
        queries.fnrhIntegrationConfigured = true
        val on = api.endOfDayPendingItems()

        fun others(items: List<EndOfDayPendingItem>) =
            items.filter { it.kind != EndOfDayPendingKind.FNRH_SUBMISSION_PENDING }
        others(off) shouldBe others(on)
        others(off).map { it.kind } shouldContainExactly
            listOf(
                EndOfDayPendingKind.FOLIO_OPEN_BALANCE,
                EndOfDayPendingKind.CASHIER_SHIFT_OPEN,
                EndOfDayPendingKind.RECEIPT_UNALLOCATED,
                EndOfDayPendingKind.REFUND_UNALLOCATED,
            )
        off.map { it.kind }.indexOf(EndOfDayPendingKind.FNRH_SUBMISSION_PENDING) shouldBe 2
        on.map { it.kind }.indexOf(EndOfDayPendingKind.FNRH_SUBMISSION_PENDING) shouldBe 2
    }

    private fun fourSubmissions() =
        listOf(
            row("PENDING", reservations[0]),
            row("PENDING", reservations[1]),
            row("PENDING", reservations[2]),
            row("FAILED", reservations[3]),
        )

    private fun row(
        status: String,
        reservation: UUID,
    ) = PendingFnrhSubmissionRow(
        "UPDATE_RESERVATION",
        status,
        reservation,
        "R-$reservation",
        1,
        "SERVER_ERROR",
        Instant.EPOCH,
    )

    private class PendingQueries : FakeReportingQueries() {
        var submissions: List<PendingFnrhSubmissionRow> = emptyList()

        override fun pendingFnrhSubmissions() = submissions

        private val folios =
            listOf(
                OpenFolioBalanceRow(
                    UUID.randomUUID(),
                    "C-1",
                    UUID.randomUUID(),
                    "R-1",
                    LocalDate.EPOCH,
                    java.math.BigDecimal("10.00"),
                ),
            )
        private val shifts =
            listOf(
                OpenCashierShiftRow(
                    UUID.randomUUID(),
                    "T-1",
                    "Caixa",
                    UUID.randomUUID(),
                    LocalDate.EPOCH,
                    Instant.EPOCH,
                ),
            )
        private val receipts =
            listOf(
                UnallocatedReceiptRequestRow(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "C-2",
                    "PIX",
                    java.math.BigDecimal("5.00"),
                    Instant.EPOCH,
                ),
            )
        private val refunds =
            listOf(
                UnallocatedRefundRequestRow(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "C-3",
                    "PIX",
                    java.math.BigDecimal("5.00"),
                    Instant.EPOCH,
                ),
            )

        override fun openFolioBalances() = folios

        override fun openCashierShifts() = shifts

        override fun unallocatedReceiptRequests() = receipts

        override fun unallocatedRefundRequests() = refunds
    }
}
