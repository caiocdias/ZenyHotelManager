package com.zeny.hotel.payments.application

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.CardNumbers
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.UserId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A execução da conciliação de um período e de um provedor (D4 a D8 da E05 do M7): confronta as transações do
 * provedor, já lidas (da porta, fora de transação, ou do extrato CSV), com os pagamentos que o `payments` registrou, e
 * grava a execução e os itens. Nunca altera intenção, venda, pagamento nem divergência já gravada (RN-03): a venda TEF
 * casada fica conferida por um item `MATCHED`, que o `PaymentsApi` expõe como `reconciledAt`.
 */
@Service
class ReconciliationService(
    private val store: ReconciliationStore,
    private val hotel: HotelApi,
    private val clock: Clock,
    private val audit: AuditContext,
    properties: PaymentsProperties,
) {
    private val tolerance: Duration = properties.reconciliation.edgeTolerance

    /**
     * Valida o período e devolve as janelas (D4): `from` não depois de `to`, até 31 dias, o adquirente só (e
     * obrigatório) no TEF e a janela já fechada (`to` antes da data operacional corrente e o fim da janela mais a
     * tolerância não depois de agora). Fora disso, `400 VALIDATION_FAILED`.
     */
    fun window(request: ReconciliationRequest): ReconciliationWindow {
        val zone = hotel.timezone()
        validate(request)
        val strictStart = request.from.atStartOfDay(zone).toInstant()
        val strictEnd =
            request.to
                .plusDays(1)
                .atStartOfDay(zone)
                .toInstant()
        if (request.to >= hotel.currentBusinessDate() || strictEnd.plus(tolerance) > clock.instant()) {
            invalid("to", "O período ainda não fechou.")
        }
        return ReconciliationWindow(strictStart, strictEnd, strictStart - tolerance, strictEnd + tolerance, zone)
    }

    /**
     * Concilia o [request] sobre o [statement] (as transações do provedor, lidas antes e sem transação) e grava a
     * execução [runId] (gerado antes da leitura, para o registro de integração) com os itens. [executedBy] é nulo no
     * job.
     */
    @Audited(PaymentsAudit.RUN_RECONCILIATION)
    @Transactional
    fun reconcile(
        runId: UUID,
        request: ReconciliationRequest,
        statement: ParsedStatement,
        source: ReconciliationSource,
        executedBy: UserId?,
    ): ReconciliationRunView {
        require((source == ReconciliationSource.STATEMENT) == (request.statementFormat != null)) {
            "O formato do extrato é do extrato, e só dele"
        }
        val window = window(request)
        val recorded =
            store.candidates(request.provider, request.acquirer, window.extendedStart, window.extendedEnd)
        val items = ReconciliationClassifier.classify(recorded, statement.transactions, request, window)
        val matched = items.count { it.result == ReconciliationResult.MATCHED }
        val draft =
            ReconciliationRunDraft(
                runId,
                request,
                source,
                window,
                statement.transactions.size,
                statement.outOfScope,
                matched,
                items.size - matched,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
                executedBy,
            )
        store.add(draft, items)
        // Só o provedor, o período e as contagens: nenhuma referência de transação (RNF-10).
        audit.created(PaymentsAudit.RECONCILIATION_RUN, runId) {
            mapOf(
                "provider" to request.provider.value,
                "acquirer" to request.acquirer,
                "source" to source.name,
                "from" to request.from.toString(),
                "to" to request.to.toString(),
                "matched" to matched,
                "divergences" to items.size - matched,
            )
        }
        return checkNotNull(store.run(runId)) { "Execução $runId gravada e não encontrada" }
    }

    private fun validate(request: ReconciliationRequest) {
        if (request.to < request.from) invalid("to", "O fim do período não pode ser antes do início.")
        if (ChronoUnit.DAYS.between(request.from, request.to) >= MAX_DAYS) {
            invalid("to", "O período vai até $MAX_DAYS dias.")
        }
        val tef = request.provider == PaymentProviderCode.TEF
        if (tef && request.acquirer == null) invalid("acquirer", "O adquirente é obrigatório na conciliação do TEF.")
        if (!tef && request.acquirer != null) invalid("acquirer", "O adquirente só se informa na conciliação do TEF.")
        if (request.acquirer != null && !acquirerAllowed(request.acquirer)) {
            invalid("acquirer", "Adquirente fora do formato.")
        }
    }

    /** Formato do adquirente, com no máximo 12 dígitos e sem cara de número de cartão (RNF-10). */
    private fun acquirerAllowed(acquirer: String): Boolean =
        ACQUIRER.matches(acquirer) &&
            acquirer.count { it.isDigit() } <= MAX_ACQUIRER_DIGITS &&
            !CardNumbers.looksLikeCardNumber(acquirer)

    private fun invalid(
        field: String,
        message: String,
    ): Nothing =
        throw InvalidInputException(
            ErrorCodes.VALIDATION_FAILED,
            message,
            listOf(FieldViolation(field, "INVALID", message)),
        )

    private companion object {
        const val MAX_DAYS = 31L
        const val MAX_ACQUIRER_DIGITS = 12
        val ACQUIRER = Regex("^[A-Z0-9_]{1,30}$")
    }
}
