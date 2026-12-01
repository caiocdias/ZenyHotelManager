package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ExceptionClasses
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A verificação da pré-autorização Smart POS pela consulta ao provedor (D6 a D10 da E23 do M7), **o único caminho que a
 * aprova**: o job `payments-terminal-checks` a repete pela cadência ([checkDue]) e o aviso do webhook só a antecipa.
 * Roda **fora de transação** (o provedor nunca é chamado dentro de uma): lê a pré-autorização, o terminal e o pedido de
 * início, consulta `terminals(provedor do pedido).operation(id da order)` e aplica o que a order diz, cada mudança na
 * sua transação ([TerminalAuthorizationOutcomes]). Os resultados são os da [TerminalCheckOutcome]: [Confirmed] é a
 * pré-autorização aprovada agora.
 *
 * - A order só vale se casa: o id gravado, a nossa referência, o terminal gravado, o valor (da order e do pagamento)
 *   e a
 *   captura manual; senão nada é gravado e a pré-autorização fica segura ([TerminalHoldReason.MISMATCH]); a venda
 *   (captura automática) nunca a confirma. A última situação da order que casa fica gravada.
 * - `AUTHORIZED`: aprovada, mesmo depois da janela e antes do vencimento gravado; `DECLINED` (`failed`) e `CANCELED`:
 *   recusada. Nos dois a verificação para. `PENDING` além da janela do pedido mais a margem
 *   (`zeny.payments.smart-pos.expiry-grace`): vence ([ExpiryProof.NotPaid]), e o pedido de cancelamento da order é
 *   gravado na mesma transação e enviado depois do commit (D8).
 * - Resposta que não se entende (`UNKNOWN_OUTCOME`): nada gravado; só segura ([TerminalHoldReason.UNKNOWN_STATE]) ao
 *   fim da janela (a pendente depois da janela mais a `late-notice-window`; a vencida, dois intervalos da cadência
 *   máxima antes do fim da janela do vencimento).
 * - Pedido nunca marcado nem enviado e vencido além da margem: vence sem consultar nem cancelar
 *   ([ExpiryProof.NeverSent]).  Marcado e nunca `SENT`, além da margem e com a marca no ambiente atual: busca a order
 *   pela
 *   referência; nenhuma prova que não existe ([ExpiryProof.NotFound]); exatamente uma que casa é gravada no pedido
 *   (pela conciliação do [PaymentRequestSender]) e aplicada como a consulta; uma que não casa, ou duas, seguram a
 *   pré-autorização ([TerminalHoldReason.MISMATCH]), e o pedido esgotado ou dispensado com a order achada a segura
 *   como [TerminalHoldReason.ORDER_NOT_RECORDED].
 * - `EXPIRED` com a order enviada e a última vista não final, dentro da `late-notice-window`: segue consultada, e a
 *   aprovada vira uma divergência `PROVIDER`, uma só (D9); a pré-autorização segue `EXPIRED`.
 *
 * Depois de cada passo a cadência anda: `checks + 1`, a próxima em `max(30 s, min(idade / 10, 30 min))` (30 min depois
 * de uma resposta que não se entende), e o aviso pendente limpo se a consulta respondeu. O log leva só o id e o motivo
 * estável, nunca texto nem dado de cartão do provedor.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da verificação; um passo por caminho
class TerminalAuthorizationChecks(
    private val authorizations: CardAuthorizationStore,
    private val terminals: TerminalAuthorizationStore,
    private val requests: PaymentProviderRequestStore,
    private val outcomes: TerminalAuthorizationOutcomes,
    private val sender: PaymentRequestSender,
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
     * Verifica as pré-autorizações devidas pela cadência, até `zeny.payments.smart-pos.checks.batch-size`, as mais
     * atrasadas primeiro; com `zeny.payments.smart-pos.polling-enabled` falso, só as avisadas, as vencidas pela
     * janela do
     * pedido e as do aprovado tardio. Cada uma é isolada. Recusa uma transação ativa.
     */
    fun checkDue(): TerminalCheckRun {
        requireNoTransaction()
        val smartPos = properties.smartPos
        val now = now()
        val due =
            reads.execute {
                terminals.dueChecks(
                    now,
                    smartPos.checks.batchSize,
                    smartPos.pollingEnabled,
                    now - smartPos.lateNoticeWindow,
                )
            }
        return due.fold(TerminalCheckRun()) { run, id -> run.with(isolated(id)) }
    }

    /** Verifica a pré-autorização [authorizationId] pela consulta ao provedor. Recusa uma transação ativa. */
    fun check(authorizationId: CardAuthorizationId): TerminalCheckOutcome {
        requireNoTransaction()
        val startedAt = now()
        val state = reads.execute { stateOf(authorizationId) } ?: return TerminalCheckOutcome.NotApplicable
        return when (val step = stepOf(state, startedAt)) {
            is Step.Skip -> skip(state, step, startedAt)
            Step.ExpireUnsent -> expireUnsent(state, startedAt)
            Step.Search -> search(state, startedAt)
            is Step.Consult -> consult(state, step.expiryDue, startedAt)
        }
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A verificação da pré-autorização no terminal não pode rodar dentro de uma transação."
        }

    @Suppress("TooGenericExceptionCaught") // cada pré-autorização é isolada: a falha de uma não para as demais
    private fun isolated(authorizationId: CardAuthorizationId): TerminalCheckOutcome? =
        try {
            check(authorizationId)
        } catch (e: RuntimeException) {
            log.warn(
                "Pagamentos: verificação da pré-autorização {} no terminal falhou ({})",
                authorizationId,
                ExceptionClasses.chain(e),
            )
            postponeAfterError(authorizationId)
            null
        }

    @Suppress("TooGenericExceptionCaught") // o adiamento é o melhor esforço: a falha só vai ao log
    private fun postponeAfterError(authorizationId: CardAuthorizationId) {
        try {
            val now = now()
            writes.executeWithoutResult {
                terminals.recordCheck(authorizationId, now, now + MAX_CHECK_DELAY, served = false)
            }
        } catch (e: RuntimeException) {
            log.warn(
                "Pagamentos: cadência da pré-autorização {} não adiada ({})",
                authorizationId,
                ExceptionClasses.chain(e),
            )
        }
    }

    /** O que a verificação precisa da pré-autorização, do terminal e do pedido de início da order. */
    private data class AuthorizationState(
        val authorization: CardAuthorization,
        val terminal: TerminalAuthorizationRecord,
        val request: PaymentProviderRequest,
    ) {
        val id: CardAuthorizationId get() = authorization.id

        /** O pedido saiu e a order está gravada. */
        val sent: Boolean get() = request.status == ProviderRequestStatus.SENT && request.remoteRef != null
    }

    private fun stateOf(authorizationId: CardAuthorizationId): AuthorizationState? {
        val authorization = authorizations.find(authorizationId)?.takeIf { it.mode == CardMode.SMART_POS }
        val terminal = authorization?.let { terminals.find(authorizationId) }
        val request = terminal?.let { requests.find(it.requestId) }
        if (authorization == null || terminal == null || request == null) return null
        return AuthorizationState(authorization, terminal, request)
    }

    /** O passo da verificação. */
    private sealed interface Step {
        /** Nada a consultar: [clearNotice] limpa o aviso pendente; [postpone] faz a cadência andar. */
        data class Skip(
            val clearNotice: Boolean,
            val postpone: Boolean,
        ) : Step

        /** Vence sem consultar: o pedido nunca saiu. */
        data object ExpireUnsent : Step

        /** Busca a order pela referência: o pedido foi marcado e nunca chegou a `SENT`. */
        data object Search : Step

        /** Consulta a order; [expiryDue]: vencida além da margem (a pendente vence). */
        data class Consult(
            val expiryDue: Boolean,
        ) : Step
    }

    private fun stepOf(
        state: AuthorizationState,
        now: Instant,
    ): Step =
        when {
            // Segura (a order não casou, ou seguiu desconhecida): nem consulta nem vence, à espera da conciliação.
            state.terminal.heldReason != null -> Step.Skip(clearNotice = true, postpone = false)

            state.authorization.status == CardAuthorizationStatus.PENDING -> pendingStepOf(state, now)

            state.authorization.status == CardAuthorizationStatus.EXPIRED -> lateStepOf(state, now)

            // Aprovada ou recusada: a verificação para (a E26 retoma para a captura e a liberação).
            else -> Step.Skip(clearNotice = true, postpone = false)
        }

    private fun pendingStepOf(
        state: AuthorizationState,
        now: Instant,
    ): Step {
        val beyondGrace = now >= state.authorization.reportExpiresAt + properties.smartPos.expiryGrace
        return when {
            state.sent -> {
                Step.Consult(expiryDue = beyondGrace)
            }

            state.request.inFlight -> {
                // A busca sai no ambiente atual do provedor: com a marca de outro, ela não prova nada.
                if (beyondGrace && markedInProviderEnvironment(state)) {
                    Step.Search
                } else {
                    Step.Skip(clearNotice = false, postpone = true)
                }
            }

            beyondGrace -> {
                Step.ExpireUnsent
            }

            else -> {
                Step.Skip(clearNotice = false, postpone = true)
            }
        }
    }

    /** A aprovação tardia: só com a order enviada, a última vista não final e dentro da `late-notice-window`. */
    private fun lateStepOf(
        state: AuthorizationState,
        now: Instant,
    ): Step {
        val withinWindow = state.authorization.updatedAt >= now - properties.smartPos.lateNoticeWindow
        return if (state.sent && state.terminal.lastFinal != true && withinWindow) {
            Step.Consult(expiryDue = false)
        } else {
            Step.Skip(clearNotice = true, postpone = false)
        }
    }

    private fun skip(
        state: AuthorizationState,
        step: Step.Skip,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        if (step.clearNotice) writes.executeWithoutResult { terminals.clearRequested(state.id, startedAt) }
        if (step.postpone) record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
        return TerminalCheckOutcome.NotApplicable
    }

    private fun expireUnsent(
        state: AuthorizationState,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val outcome = expired(state, ExpiryProof.NeverSent(state.request.id))
        record(state, startedAt, outcome, served = outcome == TerminalCheckOutcome.Expired)
        return outcome
    }

    /** Consulta a order, aplica o que ela diz e faz a cadência andar. */
    private fun consult(
        state: AuthorizationState,
        expiryDue: Boolean,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val terminal = providers.terminals(state.request.provider)
        val orderId = state.request.remoteRef
        if (terminal == null || orderId == null) {
            record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
            return TerminalCheckOutcome.NotApplicable
        }
        val outcome =
            try {
                observed(state, terminal.operation(orderId, state.request.id.toString()), expiryDue)
            } catch (e: PaymentProviderException) {
                queryFailed(state, e.failure, startedAt)
            }
        record(state, startedAt, outcome, served = outcome !is TerminalCheckOutcome.QueryFailed)
        return outcome
    }

    /**
     * O pedido marcado e nunca `SENT`, além da margem: busca a order pela referência. Nenhuma prova que não existe e
     * vence; exatamente uma que casa é gravada pela conciliação do pedido e aplicada como a consulta; uma que não casa,
     * ou duas, seguram a pré-autorização.
     */
    private fun search(
        state: AuthorizationState,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val terminal = providers.terminals(state.request.provider)
        if (terminal == null) {
            record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
            return TerminalCheckOutcome.NotApplicable
        }
        val outcome =
            try {
                val found =
                    terminal.operationsByReference(state.request.idempotencyReference, state.request.id.toString())
                val matching = found.singleOrNull()?.takeIf { matches(state, it) }
                when {
                    found.isEmpty() -> expired(state, ExpiryProof.NotFound(state.request.id))
                    matching != null -> foundOrder(state, matching)
                    else -> unmatchedSearch(state)
                }
            } catch (e: PaymentProviderException) {
                // A busca que não se entende segue a regra da consulta: segura depois da janela mais a janela do aviso.
                queryFailed(state, e.failure, startedAt)
            }
        record(state, startedAt, outcome, served = outcome !is TerminalCheckOutcome.QueryFailed)
        return outcome
    }

    /**
     * A busca achou duas orders, ou uma que não casa: nada a gravar no pedido. Com ele esgotado ou dispensado (nenhuma
     * conciliação o toma mais) e a marca presente, a pré-autorização fica segura como
     * [TerminalHoldReason.ORDER_NOT_RECORDED]; senão, como [TerminalHoldReason.MISMATCH].
     */
    private fun unmatchedSearch(state: AuthorizationState): TerminalCheckOutcome {
        log.warn("Pagamentos: busca da order da pré-autorização {} sem resultado que casa", state.id)
        val current = reads.execute { stateOf(state.id) } ?: return TerminalCheckOutcome.StillPending
        val exhausted = current.request.inFlight && current.request.status in EXHAUSTED
        return held(state, if (exhausted) TerminalHoldReason.ORDER_NOT_RECORDED else TerminalHoldReason.MISMATCH)
    }

    /**
     * A busca achou a order que casa: o pedido a grava pela conciliação (a tomada do [PaymentRequestSender]) e,
     * gravada,
     * ela é aplicada como a consulta, já vencida além da margem. Se o pedido não a gravou: com ele `FAILED` ou
     * `DISMISSED` e a marca presente, a order segura a pré-autorização ([TerminalHoldReason.ORDER_NOT_RECORDED]); em
     * qualquer outro caso (conciliação tomada por outra execução, provedor sem conexão) é passageiro.
     */
    private fun foundOrder(
        state: AuthorizationState,
        order: TerminalOperationStatus,
    ): TerminalCheckOutcome {
        sender.send(state.request.id)
        val recorded = reads.execute { stateOf(state.id) }
        return when {
            recorded != null && recorded.sent && recorded.request.remoteRef == order.orderId -> {
                observed(recorded, order, expiryDue = true)
            }

            recorded != null && recorded.request.inFlight && recorded.request.status in EXHAUSTED -> {
                log.warn("Pagamentos: order da pré-autorização {} achada pela busca e não gravada no pedido", state.id)
                held(state, TerminalHoldReason.ORDER_NOT_RECORDED)
            }

            else -> {
                TerminalCheckOutcome.StillPending
            }
        }
    }

    /** Aplica a order que a consulta devolveu; a que não casa segura a pré-autorização sem gravar mais nada. */
    private fun observed(
        state: AuthorizationState,
        order: TerminalOperationStatus,
        expiryDue: Boolean,
    ): TerminalCheckOutcome {
        if (order.orderId != state.request.remoteRef || !matches(state, order)) {
            return held(state, TerminalHoldReason.MISMATCH)
        }
        writes.executeWithoutResult { terminals.recordState(state.id, order.state, order.final) }
        return when (order.state) {
            TerminalOperationState.AUTHORIZED -> approved(state, order)

            TerminalOperationState.PENDING -> stillPending(state, expiryDue)

            TerminalOperationState.DECLINED, TerminalOperationState.CANCELED -> declined(state)

            // A order capturada ou reembolsada nunca casa (é da E26): segura por garantia.
            TerminalOperationState.APPROVED, TerminalOperationState.REFUNDED -> held(state, TerminalHoldReason.MISMATCH)
        }
    }

    /**
     * A order é a da pré-autorização: a nossa referência, o terminal gravado, o valor dela na order e no pagamento e a
     * captura manual, ainda não capturada nem reembolsada (a venda nunca casa, D3).
     */
    private fun matches(
        state: AuthorizationState,
        order: TerminalOperationStatus,
    ): Boolean =
        order.externalReference == state.request.idempotencyReference &&
            order.terminalRef == state.terminal.terminalRef &&
            order.amount == state.authorization.amount &&
            order.capture == TerminalCaptureMode.MANUAL &&
            order.state != TerminalOperationState.APPROVED &&
            order.state != TerminalOperationState.REFUNDED &&
            (order.payment?.amount ?: state.authorization.amount) == state.authorization.amount

    private fun approved(
        state: AuthorizationState,
        order: TerminalOperationStatus,
    ): TerminalCheckOutcome {
        val payment = order.payment ?: return held(state, TerminalHoldReason.MISMATCH)
        return when (outcomes.approve(state.id, state.terminal.terminalAlias, payment)) {
            ProviderApproval.AUTHORIZED -> {
                TerminalCheckOutcome.Confirmed
            }

            ProviderApproval.DISCREPANCY -> {
                sendCancellation(state.id)
                TerminalCheckOutcome.Discrepancy
            }

            ProviderApproval.UNCHANGED -> {
                TerminalCheckOutcome.AlreadyConfirmed
            }
        }
    }

    private fun stillPending(
        state: AuthorizationState,
        expiryDue: Boolean,
    ): TerminalCheckOutcome =
        when {
            state.authorization.status != CardAuthorizationStatus.PENDING -> TerminalCheckOutcome.NotApplicable
            expiryDue -> expired(state, ExpiryProof.NotPaid)
            else -> TerminalCheckOutcome.StillPending
        }

    /** Recusada ou cancelada: só a pré-autorização ainda pendente é recusada. */
    private fun declined(state: AuthorizationState): TerminalCheckOutcome =
        if (state.authorization.status == CardAuthorizationStatus.PENDING && outcomes.decline(state.id)) {
            TerminalCheckOutcome.Failed
        } else {
            TerminalCheckOutcome.NotApplicable
        }

    /**
     * A consulta falhou. A resposta que não se entende segura a pré-autorização ([TerminalHoldReason.UNKNOWN_STATE])
     * quando ela seguiu assim até o fim da janela: a pendente além da janela do pedido mais a `late-notice-window`; a
     * vencida a partir de dois intervalos da cadência máxima antes de a `late-notice-window` do vencimento acabar. O
     * resto só vai ao log, com a falha estável.
     */
    private fun queryFailed(
        state: AuthorizationState,
        failure: ProviderFailure,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val window = properties.smartPos.lateNoticeWindow
        val holdFrom =
            when (state.authorization.status) {
                CardAuthorizationStatus.PENDING -> {
                    state.authorization.reportExpiresAt.plus(window)
                }

                CardAuthorizationStatus.EXPIRED -> {
                    state.authorization.updatedAt
                        .plus(window)
                        .minus(HOLD_ZONE)
                }

                else -> {
                    null
                }
            }
        val unknownTooLong = failure == ProviderFailure.UNKNOWN_OUTCOME && holdFrom != null && startedAt >= holdFrom
        if (unknownTooLong) return held(state, TerminalHoldReason.UNKNOWN_STATE)
        log.warn("Pagamentos: consulta da order da pré-autorização {} sem resposta: {}", state.id, failure)
        return TerminalCheckOutcome.QueryFailed(failure)
    }

    private fun held(
        state: AuthorizationState,
        reason: TerminalHoldReason,
    ): TerminalCheckOutcome {
        writes.executeWithoutResult { terminals.hold(state.id, reason) }
        log.warn("Pagamentos: pré-autorização {} segura pela verificação da order: {}", state.id, reason)
        return TerminalCheckOutcome.Held(reason)
    }

    /** Vence com a [proof]; se outra verificação mudou a pré-autorização no meio, nada muda. */
    private fun expired(
        state: AuthorizationState,
        proof: ExpiryProof,
    ): TerminalCheckOutcome =
        if (outcomes.expire(state.id, proof)) {
            sendCancellation(state.id)
            TerminalCheckOutcome.Expired
        } else {
            TerminalCheckOutcome.NotApplicable
        }

    /**
     * O cancelamento da order, pedido na transação do vencimento, sai agora, fora de transação; se não sair, o job dos
     * pedidos o repete com a mesma chave. Sem pedido (a order nunca foi enviada), nada.
     */
    private fun sendCancellation(authorizationId: CardAuthorizationId) {
        requests
            .findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION)
            ?.let { sender.send(it.id) }
    }

    private fun record(
        state: AuthorizationState,
        startedAt: Instant,
        outcome: TerminalCheckOutcome,
        served: Boolean,
    ) {
        val now = now()
        // A resposta que não se entende é consultada só na cadência máxima.
        val longest = outcome == TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        val age = Duration.between(state.authorization.createdAt, now)
        val delay =
            if (longest) MAX_CHECK_DELAY else maxOf(MIN_CHECK_DELAY, minOf(age.dividedBy(AGE_DIVISOR), MAX_CHECK_DELAY))
        writes.executeWithoutResult { terminals.recordCheck(state.id, startedAt, now + delay, served) }
    }

    private fun markedInProviderEnvironment(state: AuthorizationState): Boolean {
        val marked = state.request.claimedEnvironment
        return marked != null && connections.current(state.request.provider)?.environment == marked
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun TerminalCheckRun.with(outcome: TerminalCheckOutcome?): TerminalCheckRun =
        when (outcome) {
            null -> copy(checked = checked + 1, errors = errors + 1)
            TerminalCheckOutcome.Confirmed -> copy(checked = checked + 1, confirmed = confirmed + 1)
            TerminalCheckOutcome.Expired -> copy(checked = checked + 1, expired = expired + 1)
            is TerminalCheckOutcome.Held -> copy(checked = checked + 1, held = held + 1)
            is TerminalCheckOutcome.QueryFailed -> copy(checked = checked + 1, queryFailed = queryFailed + 1)
            else -> copy(checked = checked + 1)
        }

    private companion object {
        /** A cadência (D8): a próxima em `max(30 s, min(idade / 10, 30 min))`, a mesma do Pix e da venda. */
        val MIN_CHECK_DELAY: Duration = Duration.ofSeconds(30)
        val MAX_CHECK_DELAY: Duration = Duration.ofMinutes(30)
        const val AGE_DIVISOR = 10L

        /** A zona final da janela em que a resposta desconhecida segura a pré-autorização: duas cadências máximas. */
        val HOLD_ZONE: Duration = MAX_CHECK_DELAY.multipliedBy(2)

        /** O pedido que nenhuma conciliação toma mais (ela só toma o pendente). */
        val EXHAUSTED = setOf(ProviderRequestStatus.FAILED, ProviderRequestStatus.DISMISSED)
    }
}
