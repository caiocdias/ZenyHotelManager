package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ExceptionClasses
import com.zeny.hotel.shared.Money
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O que uma verificação da devolução pela consulta ao provedor fez (D4 da E16 do M7). */
sealed interface RefundCheckOutcome {
    /** A devolução passou a `SUCCEEDED` agora; `PaymentRefunded` foi para o outbox. */
    data object Confirmed : RefundCheckOutcome

    /** A devolução passou a `FAILED` agora (não feita, ou pedido nunca enviado); `PaymentRefundFailed` saiu. */
    data object Failed : RefundCheckOutcome

    /** O provedor diz que a devolução segue em processamento. */
    data object StillProcessing : RefundCheckOutcome

    /** A observação repete o estado da devolução: nada mudou. */
    data object Unchanged : RefundCheckOutcome

    /** A observação contraria o estado final da devolução: divergência gravada, devolução intacta. */
    data class Discrepancy(
        val kind: ConfirmationDiscrepancyKind,
    ) : RefundCheckOutcome

    /** A consulta falhou, ou a resposta não casou com a devolução: nada gravado nela; a cadência segue. */
    data class QueryFailed(
        val failure: ProviderFailure,
    ) : RefundCheckOutcome

    /** Nada a consultar: devolução inexistente ou encerrada, pedido que não o permite, ou provedor sem a capacidade. */
    data object NotApplicable : RefundCheckOutcome
}

/** Quantas devoluções uma execução do job verificou, e o que aconteceu com elas (D5 da E16 do M7). */
data class RefundCheckRun(
    val checked: Int = 0,
    val confirmed: Int = 0,
    val failed: Int = 0,
    val queryFailed: Int = 0,
    val errors: Int = 0,
)

/**
 * A verificação de uma devolução pela consulta ao provedor (D4 e D5 da E16 do M7): o job `payments-refund-checks` a
 * repete pela cadência ([checkDue]). Roda **fora de transação**: a consulta ao provedor nunca fica dentro de uma. Só
 * age sobre devolução `REQUESTED`; consulta `refunds(provedor da intenção).refundStatus` e aplica o que ele diz por
 * [PaymentRefunds.apply], que é idempotente. Só aceita resposta com o nosso id e o valor da devolução; senão, falha da
 * consulta, nada aplicado.
 *
 * A venda Smart POS (E24 do M7) é verificada pela consulta da order da intenção
 * (`terminals(provedor da intenção).operation`): o reembolso único dela, com o valor da devolução e, com o pedido
 * `SENT`, o id remoto gravado, é o da devolução. O pedido `SENT` com a nossa referência como id remoto (a recusa sem
 * id do reembolso, `409`) é não feito, sem consultar. Na prova do `DISMISSED` com a marca, a order aprovada sem
 * reembolso faz o papel do `404` do Pix; a order que não se acha não prova nada.
 *
 * Pelo pedido ao provedor:
 * - `SENT`: consulta.
 * - `FAILED` (à espera do `retry` ou do `dismiss`), ou `PENDING` com a marca ou com o provedor com conexão (na fila do
 *   envio): nada a consultar.
 * - `PENDING` sem a marca, com o provedor sem conexão e a devolução pedida há mais de `unsent-timeout`: recusa com
 *   `REQUEST_NOT_SENT`, sem consultar ([PaymentRefunds.failUnsent], com a prova).
 * - `DISMISSED` sem a marca: recusa com `REQUEST_DISMISSED`, sem consultar. Com a marca no ambiente da conexão vigente:
 *   consulta; `404` do recurso prova que não existe e recusa; achada, aplica; outra falha espera. Com a marca de outro
 *   ambiente, nada é consultado nem recusado.
 *
 * Depois de cada verificação, a cadência anda: `checks + 1` e a próxima em `max(30 s, min(idade / 10, 30 min))`. A
 * falha da consulta vai ao log só com a falha estável, sem corpo.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da verificação; um passo por caminho
class RefundChecks(
    private val checks: RefundCheckStore,
    private val intents: PaymentIntentStore,
    private val refundStore: PaymentRefundStore,
    private val refunds: PaymentRefunds,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }
    private val writes = TransactionTemplate(transactionManager)

    /**
     * Verifica as devoluções devidas pela cadência, até `zeny.payments.refunds.checks.batch-size`, as mais atrasadas
     * primeiro. Cada uma é isolada: uma exceção vai ao log só com as classes, e a cadência dela anda pelo prazo máximo
     * (não toma a vez das outras). Recusa uma transação ativa.
     */
    fun checkDue(): RefundCheckRun {
        requireNoTransaction()
        val due = reads.execute { checks.due(now(), properties.refunds.checks.batchSize) }
        return due.fold(RefundCheckRun()) { run, refundId -> run.with(isolated(refundId)) }
    }

    /** Verifica a devolução [refundId] pela consulta ao provedor. Recusa uma transação ativa. */
    fun check(refundId: UUID): RefundCheckOutcome {
        requireNoTransaction()
        val state = reads.execute { stateOf(refundId) } ?: return withoutState(refundId)
        val outcome =
            when (val step = stepOf(state, now())) {
                Step.Skip -> RefundCheckOutcome.NotApplicable
                Step.NotDone -> observe(state, ProviderRefundState.NOT_DONE)
                is Step.Refuse -> refuse(state, step.code, step.proof)
                is Step.Consult -> consult(state, step)
            }
        val now = now()
        val age = Duration.between(state.record.requestedAt, now)
        val delay = maxOf(MIN_CHECK_DELAY, minOf(age.dividedBy(AGE_DIVISOR), MAX_CHECK_DELAY))
        writes.executeWithoutResult { checks.record(refundId, now + delay) }
        return outcome
    }

    /**
     * A devolução não existe ou não tem o que consultar (sem o pedido ao provedor, a intenção ou o `endToEndId`): uma
     * linha de cadência órfã é adiada pelo prazo máximo, para não tomar a vez das outras a cada rodada; o log leva só
     * o id.
     */
    private fun withoutState(refundId: UUID): RefundCheckOutcome {
        val now = now()
        val orphan = writes.execute { checks.record(refundId, now + MAX_CHECK_DELAY) } == true
        if (orphan) log.warn("Pagamentos: cadência da devolução {} sem o que consultar; adiada", refundId)
        return RefundCheckOutcome.NotApplicable
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A verificação da devolução não pode rodar dentro de uma transação."
        }

    @Suppress("TooGenericExceptionCaught") // cada devolução é isolada: a falha de uma não para as demais
    private fun isolated(refundId: UUID): RefundCheckOutcome? =
        try {
            check(refundId)
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: verificação da devolução {} falhou ({})", refundId, ExceptionClasses.chain(e))
            postponeAfterError(refundId)
            null
        }

    @Suppress("TooGenericExceptionCaught") // o adiamento é o melhor esforço: a falha só vai ao log
    private fun postponeAfterError(refundId: UUID) {
        try {
            val now = now()
            writes.executeWithoutResult { checks.record(refundId, now + MAX_CHECK_DELAY) }
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: cadência da devolução {} não adiada ({})", refundId, ExceptionClasses.chain(e))
        }
    }

    /**
     * O que a verificação precisa da devolução, da intenção e do provedor: o `endToEndId` do Pix recebido ou, na venda
     * Smart POS, o id da order (um dos dois).
     */
    private data class RefundState(
        val record: RefundRecord,
        val provider: PaymentProviderCode,
        val endToEndId: String?,
        val orderId: String?,
        val reference: String,
    ) {
        /** O reembolso Smart POS recusado sem id: o pedido `SENT` gravou a nossa referência como id remoto. */
        val refusedWithoutId: Boolean
            get() =
                orderId != null && record.requestStatus == ProviderRequestStatus.SENT &&
                    record.requestRemoteRef == reference
    }

    private fun stateOf(refundId: UUID): RefundState? {
        val record = checks.find(refundId) ?: return null
        val refund = refundStore.refund(refundId)
        val intent = intents.intent(record.intentId)
        val endToEndId = intent?.endToEndId
        val orderId = if (intent != null && endToEndId == null) intents.terminalOrder(intent.id)?.orderId else null
        val target = endToEndId ?: orderId
        return if (refund == null || intent == null || target == null) {
            null
        } else {
            RefundState(record, intent.provider, endToEndId, orderId, refund.reference)
        }
    }

    /** O passo da verificação. */
    private sealed interface Step {
        /** Nada a consultar nem a recusar. */
        data object Skip : Step

        /** O adquirente recusou o reembolso sem id (o marcador do pedido): não feita, sem consultar. */
        data object NotDone : Step

        /** Recusa sem consultar, com o [code] e a [proof] de que o pedido nunca saiu. */
        data class Refuse(
            val code: String,
            val proof: UnsentProof,
        ) : Step

        /** Consulta o provedor; [notFoundProof] é o ambiente da marca, se o `404` do recurso recusa a devolução. */
        data class Consult(
            val notFoundProof: UnsentProof.NotFound?,
        ) : Step
    }

    private fun stepOf(
        state: RefundState,
        now: Instant,
    ): Step {
        val record = state.record
        return when {
            record.status != PaymentRefundStatus.REQUESTED -> Step.Skip
            state.refusedWithoutId -> Step.NotDone
            record.requestStatus == ProviderRequestStatus.SENT -> Step.Consult(null)
            record.requestStatus == ProviderRequestStatus.PENDING -> pendingStepOf(state, now)
            record.requestStatus == ProviderRequestStatus.DISMISSED -> dismissedStepOf(state)
            else -> Step.Skip
        }
    }

    /** `PENDING`: sem a marca, sem conexão e passado o prazo, nunca vai sair; com conexão, o envio o pega. */
    private fun pendingStepOf(
        state: RefundState,
        now: Instant,
    ): Step {
        val record = state.record
        val beyondTimeout = now >= record.requestedAt + properties.refunds.unsentTimeout
        return if (!record.requestInFlight && beyondTimeout && connections.current(state.provider) == null) {
            Step.Refuse(REQUEST_NOT_SENT, UnsentProof.NoMark(record.requestId))
        } else {
            Step.Skip
        }
    }

    /** `DISMISSED`: sem a marca, nada saiu; com ela, só a consulta no ambiente da marca prova. */
    private fun dismissedStepOf(state: RefundState): Step {
        val record = state.record
        if (!record.requestInFlight) return Step.Refuse(REQUEST_DISMISSED, UnsentProof.NoMark(record.requestId))
        val environment = connections.current(state.provider)?.environment
        return if (environment != null && environment == record.requestEnvironment) {
            Step.Consult(UnsentProof.NotFound(record.requestId, environment))
        } else {
            Step.Skip
        }
    }

    private fun refuse(
        state: RefundState,
        code: String,
        proof: UnsentProof,
    ): RefundCheckOutcome =
        when (refunds.failUnsent(state.record.refundId, code, proof)) {
            RefundOutcome.Failed -> RefundCheckOutcome.Failed
            else -> RefundCheckOutcome.NotApplicable
        }

    /** Consulta o provedor e aplica o que ele diz; a falha da consulta só vai ao log. */
    @Suppress("ReturnCount") // o caminho da venda Smart POS e a capacidade ausente são saídas
    private fun consult(
        state: RefundState,
        step: Step.Consult,
    ): RefundCheckOutcome {
        val endToEndId = state.endToEndId ?: return consultOrder(state, step, checkNotNull(state.orderId))
        val provider = providers.refunds(state.provider) ?: return RefundCheckOutcome.NotApplicable
        return try {
            val found =
                provider.refundStatus(endToEndId, state.reference, state.record.requestId.toString())
            if (matches(state, found)) {
                observe(state, found.state)
            } else {
                unmatched(state)
            }
        } catch (e: PaymentProviderException) {
            queryFailed(state, step, e.failure)
        }
    }

    private fun matches(
        state: RefundState,
        found: ProviderRefundStatus,
    ): Boolean = found.refundId == state.reference && found.amount == state.record.amount

    /**
     * Consulta a order [orderId] da venda Smart POS e aplica o que o reembolso dela diz. A order aprovada sem reembolso
     * só recusa a devolução com a prova do `DISMISSED` com a marca; qualquer falha da consulta (inclusive a order que
     * não se acha) só vai ao log.
     */
    private fun consultOrder(
        state: RefundState,
        step: Step.Consult,
        orderId: String,
    ): RefundCheckOutcome {
        val terminal = providers.terminals(state.provider) ?: return RefundCheckOutcome.NotApplicable
        return try {
            val order = terminal.operation(orderId, state.record.requestId.toString())
            val refund = order.refund
            val proof = step.notFoundProof
            when {
                order.orderId != orderId -> {
                    unmatched(state)
                }

                refund != null && matchesOrderRefund(state, refund) -> {
                    observe(state, refund.state)
                }

                refund == null && order.state == TerminalOperationState.APPROVED && proof != null -> {
                    refuse(state, REQUEST_DISMISSED, proof)
                }

                else -> {
                    unmatched(state)
                }
            }
        } catch (e: PaymentProviderException) {
            log.warn("Pagamentos: verificação da devolução {} sem resposta: {}", state.record.refundId, e.failure)
            RefundCheckOutcome.QueryFailed(e.failure)
        }
    }

    /** O reembolso da order é o da devolução: o valor dela e, com o pedido `SENT`, o id remoto gravado. */
    private fun matchesOrderRefund(
        state: RefundState,
        refund: TerminalRefund,
    ): Boolean {
        val record = state.record
        val sameId =
            record.requestStatus != ProviderRequestStatus.SENT || refund.providerRefundId == record.requestRemoteRef
        return refund.amount == record.amount && sameId
    }

    private fun observe(
        state: RefundState,
        observed: ProviderRefundState,
    ): RefundCheckOutcome {
        val observation =
            when (observed) {
                ProviderRefundState.PROCESSING -> return RefundCheckOutcome.StillProcessing
                ProviderRefundState.REFUNDED -> RefundObservation.Refunded
                ProviderRefundState.NOT_DONE -> RefundObservation.NotDone(NOT_DONE)
            }
        return when (val outcome = refunds.apply(state.record.refundId, observation, now())) {
            RefundOutcome.Confirmed -> RefundCheckOutcome.Confirmed
            RefundOutcome.Failed -> RefundCheckOutcome.Failed
            is RefundOutcome.Unchanged -> RefundCheckOutcome.Unchanged
            is RefundOutcome.Discrepancy -> RefundCheckOutcome.Discrepancy(outcome.kind)
        }
    }

    /** A resposta de outro id ou de outro valor não é desta devolução: nada aplicado; o log leva só o id. */
    private fun unmatched(state: RefundState): RefundCheckOutcome {
        log.warn("Pagamentos: resposta da consulta da devolução {} não casa com ela", state.record.refundId)
        return RefundCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
    }

    private fun queryFailed(
        state: RefundState,
        step: Step.Consult,
        failure: ProviderFailure,
    ): RefundCheckOutcome {
        val proof = step.notFoundProof
        if (failure == ProviderFailure.NOT_FOUND && proof != null) return refuse(state, REQUEST_DISMISSED, proof)
        log.warn("Pagamentos: verificação da devolução {} sem resposta: {}", state.record.refundId, failure)
        return RefundCheckOutcome.QueryFailed(failure)
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun RefundCheckRun.with(outcome: RefundCheckOutcome?): RefundCheckRun =
        when (outcome) {
            null -> copy(checked = checked + 1, errors = errors + 1)
            RefundCheckOutcome.Confirmed -> copy(checked = checked + 1, confirmed = confirmed + 1)
            RefundCheckOutcome.Failed -> copy(checked = checked + 1, failed = failed + 1)
            is RefundCheckOutcome.QueryFailed -> copy(checked = checked + 1, queryFailed = queryFailed + 1)
            else -> copy(checked = checked + 1)
        }

    companion object {
        /** A cadência: a próxima verificação em `max(30 s, min(idade / 10, 30 min))`, a mesma da cobrança. */
        private val MIN_CHECK_DELAY: Duration = Duration.ofSeconds(30)
        private val MAX_CHECK_DELAY: Duration = Duration.ofMinutes(30)
        private const val AGE_DIVISOR = 10L

        /** Os códigos estáveis da recusa da devolução. */
        const val NOT_DONE = "PROVIDER_NOT_DONE"
        const val REQUEST_NOT_SENT = "REQUEST_NOT_SENT"
        const val REQUEST_DISMISSED = "REQUEST_DISMISSED"
    }
}
