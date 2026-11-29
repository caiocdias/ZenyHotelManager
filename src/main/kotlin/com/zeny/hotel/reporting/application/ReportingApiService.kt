package com.zeny.hotel.reporting.application

import com.zeny.hotel.reporting.ArchivedReport
import com.zeny.hotel.reporting.DailyStatisticsSnapshot
import com.zeny.hotel.reporting.EndOfDayPendingItem
import com.zeny.hotel.reporting.EndOfDayPendingKind
import com.zeny.hotel.reporting.ReportingApi
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate

/**
 * A fachada da [ReportingApi] (M6 E23): um único bean para a API pública, que delega ao snapshot (na transação de quem
 * chama, `REQUIRED`), ao arquivo por data (uma transação própria por tipo) e às pendências da RF-FEC-04. Sem checar
 * permissão. O snapshot abre a transação por `TransactionTemplate` e não por `@Transactional`, porque é uma escrita de
 * sistema, sem trilha própria (a regra de arquitetura exige `@Audited` em toda escrita anotada).
 */
@Service
class ReportingApiService(
    private val snapshots: DailyStatisticsService,
    private val archive: DayReportsArchive,
    private val pending: EndOfDayPendingService,
    private val queries: ReportingQueries,
    transactionManager: PlatformTransactionManager,
) : ReportingApi {
    private val required = TransactionTemplate(transactionManager)

    override fun snapshotDailyStatistics(date: LocalDate): DailyStatisticsSnapshot =
        checkNotNull(required.execute { snapshots.snapshotDailyStatistics(date) })

    override fun archiveDayReports(date: LocalDate): List<ArchivedReport> = archive.archiveAll(date)

    override fun endOfDayPendingItems(): List<EndOfDayPendingItem> {
        val current = pending.loadWithoutAuthorization()
        return current.folios.map {
            EndOfDayPendingItem(
                EndOfDayPendingKind.FOLIO_OPEN_BALANCE,
                it.folioId,
                "conta ${it.folioNumber} da reserva ${it.reservationCode}",
            )
        } +
            current.cashierShifts.map {
                EndOfDayPendingItem(
                    EndOfDayPendingKind.CASHIER_SHIFT_OPEN,
                    it.shiftId,
                    "caixa ${it.shiftNumber} aberto em ${it.openedOn}",
                )
            } +
            fnrhItems(current.fnrhSubmissions) +
            current.receiptRequests.map {
                EndOfDayPendingItem(
                    EndOfDayPendingKind.RECEIPT_UNALLOCATED,
                    it.receiptRequestId,
                    "recebimento ${it.method} a alocar da conta ${it.folioNumber}",
                )
            } +
            current.refundRequests.map {
                EndOfDayPendingItem(
                    EndOfDayPendingKind.REFUND_UNALLOCATED,
                    it.refundRequestId,
                    "reembolso ${it.method} a alocar da conta ${it.folioNumber}",
                )
            }
    }

    /**
     * Um item por submissão com a integração da FNRH configurada; sem ela, um único item agrupado (M8 E19), só com
     * número e status (RN-13): nenhum id nem código de reserva.
     */
    private fun fnrhItems(submissions: List<PendingFnrhSubmission>): List<EndOfDayPendingItem> =
        when {
            queries.fnrhIntegrationConfigured() -> {
                submissions.map {
                    EndOfDayPendingItem(
                        EndOfDayPendingKind.FNRH_SUBMISSION_PENDING,
                        it.reservationId,
                        "FNRH ${it.operation} ${it.status}",
                    )
                }
            }

            submissions.isEmpty() -> {
                emptyList()
            }

            else -> {
                val byStatus = submissions.groupingBy { it.status }.eachCount()
                val counts = GROUPED_STATUSES.filter { (byStatus[it] ?: 0) > 0 }.joinToString { "$it ${byStatus[it]}" }
                listOf(
                    EndOfDayPendingItem(
                        EndOfDayPendingKind.FNRH_SUBMISSION_PENDING,
                        EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE,
                        "FNRH sem integração configurada: ${submissions.size} submissões ($counts)",
                    ),
                )
            }
        }

    private companion object {
        /** A ordem fixa dos status no detalhe do item agrupado. */
        val GROUPED_STATUSES = listOf("PENDING", "FAILED", "INVALID")
    }
}
