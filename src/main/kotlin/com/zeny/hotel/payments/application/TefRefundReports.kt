package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardResult
import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.domain.CardAuthorizationReportKind
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Um reporte do terminal sobre um estorno TEF como está gravado (`payments.tef_refund_report`, *append-only*: a
 * correção é linha nova, RN-03), no molde do reporte da pré-autorização. Nunca o número do cartão nem o CVV (RNF-10);
 * o `toString` e o retrato da trilha não mostram o NSU nem a autorização.
 */
@Suppress("LongParameterList") // as colunas do reporte
data class TefRefundReport(
    val id: UUID,
    val refundId: UUID,
    val terminalId: String,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val amount: Money,
    val result: CardResult,
    val outcome: CardReportOutcome,
    val declineCode: String?,
    val reportedBy: UserId?,
    val reportedAt: Instant,
) {
    /** Se o [report] repete este reporte: os mesmos dados, nenhum a mais nem a menos (a idempotência). */
    fun repeatedBy(report: CardReport): Boolean =
        terminalId == report.terminalId &&
            acquirer == report.acquirer &&
            nsu == report.nsu &&
            authorizationCode == report.authorizationCode &&
            brand == report.brand &&
            last4 == report.last4 &&
            amount == report.amount &&
            (result == CardResult.APPROVED) == report.approved &&
            declineCode == report.declineCode

    /** O retrato da trilha, com quem reportou; sem NSU, autorização, bandeira nem 4 últimos. */
    fun auditState(): Map<String, Any?> =
        mapOf(
            "refundId" to refundId.toString(),
            "terminalId" to terminalId,
            "acquirer" to acquirer,
            "amount" to amount.amount.toPlainString(),
            "result" to result.name,
            "outcome" to outcome.name,
            "declineCode" to declineCode,
            "reportedBy" to reportedBy?.value?.toString(),
            "hasNsu" to (nsu != null),
            "hasAuthorizationCode" to (authorizationCode != null),
        )

    override fun toString(): String = "TefRefundReport(id=$id, refundId=$refundId, outcome=$outcome)"

    companion object {
        /** O reporte do [report] para o estorno [refundId], com o [outcome] que ele teve. */
        fun of(
            refundId: UUID,
            report: CardReport,
            outcome: CardReportOutcome,
            reportedBy: UserId?,
            reportedAt: Instant,
        ) = TefRefundReport(
            UuidV7.generate(),
            refundId,
            report.terminalId,
            report.acquirer,
            report.nsu,
            report.authorizationCode,
            report.brand,
            report.last4,
            report.amount,
            if (report.approved) CardResult.APPROVED else CardResult.DECLINED,
            outcome,
            report.declineCode,
            reportedBy,
            reportedAt,
        )
    }
}

/** Os reportes do terminal sobre os estornos TEF (`payments.tef_refund_report`, *append-only*). */
interface TefRefundReportStore {
    /** Grava o reporte; o terminal e o NSU já gravados (inclusive na corrida): `DuplicateKeyException`. */
    fun add(report: TefRefundReport)

    /** O reporte de estorno do terminal e do NSU (normalizados); `null` se não há. */
    fun find(
        terminalId: String,
        nsu: String,
    ): TefRefundReport?
}

/**
 * O reporte do estorno TEF em duas fases (E25 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: o terminal diz o
 * resultado do estorno pedido pelo [TefRefunds], e o aprovado confirma a devolução pela [PaymentRefunds.apply] (o
 * `PaymentRefunded` que o `billing` registra), o recusado a falha. Idempotente por terminal e NSU. Trava a intenção e
 * depois a devolução, a ordem do pedido, da [PaymentRefunds] e do vencimento pelo job: o reporte e o vencimento se
 * enfileiram, e o aprovado depois do vencimento cai na divergência, nunca no `PaymentRefunded`. Não confere permissão.
 * Nada de NSU ou autorização em log, trilha ou texto de erro.
 */
@Service
@Suppress("LongParameterList") // as portas do reporte e as dos outros tipos de operação no terminal
class TefRefundReports(
    private val reports: TefRefundReportStore,
    private val tefRefunds: TefRefundStore,
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val paymentRefunds: PaymentRefunds,
    private val transactions: CardTransactionStore,
    private val authorizationReports: CardAuthorizationReportStore,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
) {
    /**
     * Aplica o [report] do terminal ao estorno TEF [refundId] (ver
     * [com.zeny.hotel.payments.PaymentsApi.reportCardRefundResult]). Devolução inexistente ou que não é estorno TEF:
     * `IllegalArgumentException`. Com o par já gravado, repete o resultado (mesma devolução, mesmos dados) ou recusa
     * com `409 CARD_REPORT_CONFLICT`; o par já gravado como venda, captura, pré-autorização ou liberação também é o
     * `409`; senão confere o valor e aplica pela situação da devolução. O `23505` da corrida entre dois reportes do
     * mesmo par também é o `409`, nunca um `500`.
     */
    @Audited(PaymentsAudit.REPORT_TEF_REFUND)
    @Transactional
    fun report(
        refundId: UUID,
        report: CardReport,
    ): CardReportOutcome {
        report.nsu?.let { transactions.lockPair(report.terminalId, it) }
        val refund = locked(refundId)
        // O par já gravado vem antes do valor: o replay de um estorno gravado nunca manda desfazê-lo.
        val known = report.nsu?.let { reports.find(report.terminalId, it) }
        if (known == null && report.nsu?.let { inAnotherKind(report.terminalId, it) } == true) throw conflict()
        if (known == null && report.amount != refund.amount) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AMOUNT_MISMATCH,
                "O valor do estorno no terminal não é o valor da devolução.",
            )
        }
        return when {
            known != null -> repeated(refund, known, report)
            report.approved -> approved(refund, report)
            else -> declined(refund, report)
        }
    }

    /**
     * A devolução [refundId], travada depois da intenção dela (a intenção da devolução nunca muda, então lê-la antes da
     * trava é seguro). Só o estorno TEF (com a linha em `payments.tef_refund`) é reportado aqui.
     */
    private fun locked(refundId: UUID): PaymentRefund {
        requireNotNull(tefRefunds.expiresAt(refundId)) { "A devolução $refundId não é um estorno TEF" }
        val intentId = requireNotNull(refunds.refund(refundId)) { "Devolução $refundId inexistente" }.intentId
        checkNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        return checkNotNull(refunds.refundForUpdate(refundId)) { "Devolução $refundId inexistente" }
    }

    /** O mesmo reporte de novo devolve o mesmo resultado, sem trilha nem evento; qualquer outro, conflito. */
    private fun repeated(
        refund: PaymentRefund,
        known: TefRefundReport,
        report: CardReport,
    ): CardReportOutcome {
        if (known.refundId != refund.id || !known.repeatedBy(report)) throw conflict()
        audit.noChanges()
        return known.outcome
    }

    /**
     * O aprovado: na devolução `REQUESTED`, grava `RECORDED` e a confirma (`PaymentRefunded`). Na `FAILED` (vencida ou
     * recusada), o terminal já devolveu: grava `DISCREPANCY` e a divergência `REFUNDED_AFTER_FAILURE`, sem evento. Na
     * `SUCCEEDED` por outro NSU, grava `DISCREPANCY` e nada mais (a conciliação é da E05).
     */
    private fun approved(
        refund: PaymentRefund,
        report: CardReport,
    ): CardReportOutcome {
        val now = now()
        return when (refund.status) {
            PaymentRefundStatus.REQUESTED -> {
                record(TefRefundReport.of(refund.id, report, CardReportOutcome.RECORDED, actor(), now))
                paymentRefunds.apply(refund.id, RefundObservation.Refunded, now)
                CardReportOutcome.RECORDED
            }

            PaymentRefundStatus.FAILED -> {
                record(TefRefundReport.of(refund.id, report, CardReportOutcome.DISCREPANCY, actor(), now))
                paymentRefunds.apply(refund.id, RefundObservation.Refunded, now)
                CardReportOutcome.DISCREPANCY
            }

            PaymentRefundStatus.SUCCEEDED -> {
                record(TefRefundReport.of(refund.id, report, CardReportOutcome.DISCREPANCY, actor(), now))
                CardReportOutcome.DISCREPANCY
            }
        }
    }

    /** O recusado: na devolução `REQUESTED`, grava e a falha com [DECLINED_CODE]; com ela já final, nada a gravar. */
    private fun declined(
        refund: PaymentRefund,
        report: CardReport,
    ): CardReportOutcome {
        if (refund.status != PaymentRefundStatus.REQUESTED) {
            audit.noChanges()
            return CardReportOutcome.DECLINED
        }
        val now = now()
        record(TefRefundReport.of(refund.id, report, CardReportOutcome.DECLINED, actor(), now))
        paymentRefunds.apply(refund.id, RefundObservation.NotDone(DECLINED_CODE), now)
        return CardReportOutcome.DECLINED
    }

    /**
     * Um terminal e um NSU são uma operação só no terminal (E19 do M7): o par já gravado como transação de cartão
     * (venda ou captura) ou como reporte de pré-autorização ou de liberação.
     */
    private fun inAnotherKind(
        terminalId: String,
        nsu: String,
    ): Boolean =
        CardTransactionKind.entries.any { transactions.find(terminalId, nsu, it) != null } ||
            CardAuthorizationReportKind.entries.any { authorizationReports.find(terminalId, nsu, it) != null }

    /** Grava o reporte e o põe na trilha; a corrida no índice do terminal e do NSU é o conflito. */
    private fun record(report: TefRefundReport) {
        try {
            reports.add(report)
        } catch (_: DuplicateKeyException) {
            throw conflict()
        }
        audit.created(PaymentsAudit.TEF_REFUND_REPORT, report.id) { report.auditState() }
    }

    private fun conflict() =
        ConflictException(
            PaymentsErrorCodes.CARD_REPORT_CONFLICT,
            "O terminal e o NSU já foram reportados com outros dados ou para outra operação.",
        )

    private fun actor(): UserId? = currentActor.currentOrNull()?.userId

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** O código estável da devolução TEF recusada no terminal (nunca o código do adquirente). */
        const val DECLINED_CODE = "TEF_REFUND_DECLINED"
    }
}
