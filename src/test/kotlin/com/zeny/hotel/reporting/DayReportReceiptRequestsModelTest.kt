package com.zeny.hotel.reporting

import com.zeny.hotel.reporting.application.DayPanel
import com.zeny.hotel.reporting.application.DayPanelRooms
import com.zeny.hotel.reporting.application.DayReportModel
import com.zeny.hotel.reporting.application.EndOfDayPending
import com.zeny.hotel.reporting.application.PendingReceiptRequest
import com.zeny.hotel.shared.Money
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Ataque do testador de etapa ao modelo do PDF da data (D7 da E15 do M7; lacuna da revisão da Task 3): a pendência
 * "a alocar" vira a lista `pending.receiptRequests`, uma entrada por pedido, só com o número da conta, a forma, o
 * valor e o instante da confirmação (sem os ids nem nome).
 */
class DayReportReceiptRequestsModelTest {
    private val date = LocalDate.of(2056, 7, 2)
    private val confirmedAt = Instant.parse("2056-07-02T13:14:15.123456Z")

    private fun modelWith(requests: List<PendingReceiptRequest>): Map<String, Any?> =
        DayReportModel.of(
            DailyStatisticsSnapshot(
                date,
                1,
                2,
                3,
                4,
                5,
                6,
                7,
                8,
                9,
                Money.of("10.00"),
                Money.of("11.00"),
                Money.of("0.00"),
                Money.of("12.00"),
                null,
                null,
                null,
            ),
            DayPanel(date, emptyList(), DayPanelRooms(1, 2, 3, 4, 5, 6, 7, 8, 9)),
            EndOfDayPending(emptyList(), emptyList(), emptyList(), requests),
        )

    private fun pending(
        number: String,
        amount: Money,
    ) = PendingReceiptRequest(UUID.randomUUID(), UUID.randomUUID(), number, "PIX", amount, confirmedAt)

    private fun entry(
        number: String,
        amount: Money,
    ) = mapOf("number" to number, "method" to "PIX", "amount" to amount, "confirmedAt" to confirmedAt)

    @Suppress("UNCHECKED_CAST")
    private fun receiptRequestsOf(model: Map<String, Any?>): List<Map<String, Any?>> =
        (model["pending"] as Map<String, Any?>)["receiptRequests"] as List<Map<String, Any?>>

    @Test
    fun `each unallocated receipt is one entry with the folio number, the method, the amount and the instant`() {
        val requests =
            listOf(
                pending("C-77", Money.of("150.00")),
                pending("C-78", Money.of("0.01")),
            )

        receiptRequestsOf(modelWith(requests)) shouldBe
            listOf(
                entry("C-77", Money.of("150.00")),
                entry("C-78", Money.of("0.01")),
            )
    }

    @Test
    fun `without unallocated receipts the list is empty, not missing`() {
        receiptRequestsOf(modelWith(emptyList())) shouldBe emptyList()
    }
}
