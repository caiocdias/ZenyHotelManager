package com.zeny.hotel.reporting.application

import com.zeny.hotel.reporting.ReportingPermissions
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Uma conta aberta de reserva encerrada com saldo (positivo: o hóspede deve; negativo: o hotel deve). */
data class PendingFolio(
    val folioId: UUID,
    val folioNumber: String,
    val reservationId: UUID,
    val reservationCode: String,
    val departure: LocalDate,
    val balance: Money,
)

/** Um turno de caixa aberto. */
data class PendingCashierShift(
    val shiftId: UUID,
    val shiftNumber: String,
    val cashPointName: String,
    val operatorId: UUID,
    val openedOn: LocalDate,
    val openedAt: Instant,
)

/** Uma submissão à FNRH que ainda não foi enviada com sucesso. */
data class PendingFnrhSubmission(
    val operation: String,
    val status: String,
    val reservationId: UUID,
    val reservationCode: String?,
    val attempts: Int,
    val lastFailure: String?,
    val createdAt: Instant,
)

/**
 * Um recebimento "a alocar" (M7 E15, D7): o pagamento integrado chegou e não coube em turno aberto nem em conta
 * aberta; espera a alocação manual. [method] é a forma (`PIX` hoje).
 */
data class PendingReceiptRequest(
    val receiptRequestId: UUID,
    val folioId: UUID,
    val folioNumber: String,
    val method: String,
    val amount: Money,
    val confirmedAt: Instant,
)

/**
 * Um reembolso "a alocar" (M7 E17, D7): a devolução foi confirmada pelo provedor e não coube em turno aberto nem em
 * conta aberta; espera a alocação manual. [method] é a forma (`PIX` hoje); [settledAt] é a confirmação.
 */
data class PendingRefundRequest(
    val refundRequestId: UUID,
    val folioId: UUID,
    val folioNumber: String,
    val method: String,
    val amount: Money,
    val settledAt: Instant,
)

/**
 * As pendências do fechamento do dia. [receiptRequests] e [refundRequests] vêm por último, com valor padrão vazio,
 * para quem já monta as três primeiras listas.
 */
data class EndOfDayPending(
    val folios: List<PendingFolio>,
    val cashierShifts: List<PendingCashierShift>,
    val fnrhSubmissions: List<PendingFnrhSubmission>,
    val receiptRequests: List<PendingReceiptRequest> = emptyList(),
    val refundRequests: List<PendingRefundRequest> = emptyList(),
)

/**
 * As pendências do fechamento do dia (RF-REL, M6 E09, D4), no estado corrente: contas abertas de reservas já
 * encerradas com saldo, turnos de caixa abertos, submissões à FNRH `PENDING`, `FAILED` e `INVALID` e recebimentos
 * integrados "a alocar" (M7 E15) e reembolsos integrados "a alocar" (M7 E17). Só números,
 * códigos e ids, sem nome de hóspede (RN-13). Exige `reporting.pending.read`.
 */
@Service
class EndOfDayPendingService(
    private val queries: ReportingQueries,
    private val authorization: Authorization,
) {
    @Transactional(readOnly = true)
    fun pending(): EndOfDayPending {
        authorization.require(ReportingPermissions.PENDING_READ)
        return loadWithoutAuthorization()
    }

    /**
     * As mesmas pendências **sem conferir permissão**, para o arquivo por data (M6 E23) e para as pendências do
     * fechamento (`ReportingApi.endOfDayPendingItems()`, M6 E13), cujo chamador (o fechamento) já se autorizou: só
     * essas duas as chamam. Roda na transação de quem chama.
     */
    @Transactional(readOnly = true)
    fun loadWithoutAuthorization(): EndOfDayPending =
        EndOfDayPending(
            folios =
                queries.openFolioBalances().map {
                    PendingFolio(
                        it.folioId,
                        it.folioNumber,
                        it.reservationId,
                        it.reservationCode,
                        it.departure,
                        Money.of(it.balance),
                    )
                },
            cashierShifts =
                queries.openCashierShifts().map {
                    PendingCashierShift(
                        it.shiftId,
                        it.shiftNumber,
                        it.cashPointName,
                        it.operatorId,
                        it.openedOn,
                        it.openedAt,
                    )
                },
            fnrhSubmissions =
                queries.pendingFnrhSubmissions().map {
                    PendingFnrhSubmission(
                        it.operation,
                        it.status,
                        it.reservationId,
                        it.reservationCode,
                        it.attempts,
                        it.lastFailure,
                        it.createdAt,
                    )
                },
            receiptRequests =
                queries.unallocatedReceiptRequests().map {
                    PendingReceiptRequest(
                        it.receiptRequestId,
                        it.folioId,
                        it.folioNumber,
                        it.method,
                        Money.of(it.amount),
                        it.confirmedAt,
                    )
                },
            refundRequests =
                queries.unallocatedRefundRequests().map {
                    PendingRefundRequest(
                        it.refundRequestId,
                        it.folioId,
                        it.folioNumber,
                        it.method,
                        Money.of(it.amount),
                        it.settledAt,
                    )
                },
        )
}
