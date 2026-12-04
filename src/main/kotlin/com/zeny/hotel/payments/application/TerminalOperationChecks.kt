package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.domain.ProviderRequestOperation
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

/** O que uma verificação da operação de terminal pela consulta ao provedor fez (D5 e D6 da E18 do M7). */
sealed interface TerminalCheckOutcome {
    /** A venda aprovada foi gravada e a intenção passou a `SUCCEEDED` agora; `PaymentSucceeded` foi para o outbox. */
    data object Confirmed : TerminalCheckOutcome

    /** O mesmo pagamento já confirmou a intenção: nada mudou. */
    data object AlreadyConfirmed : TerminalCheckOutcome

    /** A order foi recusada ou cancelada: a intenção passou a `FAILED` agora, sem venda. */
    data object Failed : TerminalCheckOutcome

    /** A intenção venceu sem pagamento agora, com prova. */
    data object Expired : TerminalCheckOutcome

    /** A order segue sem decisão (ou a busca da order não decidiu nada): a intenção segue pendente. */
    data object StillPending : TerminalCheckOutcome

    /**
     * Um pagamento aprovado numa intenção já final (vencida, recusada, ou confirmada por outro pagamento da mesma
     * order): a venda `DISCREPANCY` e a divergência `CARD_APPROVED_AFTER_FINAL` gravadas (uma vez), sem evento.
     */
    data object Discrepancy : TerminalCheckOutcome

    /** A intenção ficou segura agora pelo [reason]: sai da verificação automática e não vence. */
    data class Held(
        val reason: TerminalHoldReason,
    ) : TerminalCheckOutcome

    /**
     * A consulta não decidiu nada: falha de transporte ou do provedor, ou a resposta não se entende
     * ([ProviderFailure.UNKNOWN_OUTCOME], consultada de novo só na cadência máxima). Nada gravado na intenção.
     */
    data class QueryFailed(
        val failure: ProviderFailure,
    ) : TerminalCheckOutcome

    /**
     * Nada a consultar ou a mudar: intenção inexistente, segura, ainda não enviada e não vencida, vencida sem order a
     * consultar (ou com a última vista final, ou fora da janela do aviso tardio), a order que não muda uma intenção já
     * concluída, ou provedor sem a capacidade.
     */
    data object NotApplicable : TerminalCheckOutcome
}

/** Quantas operações uma execução do job verificou, e o que aconteceu com elas (D8 da E18 do M7). */
data class TerminalCheckRun(
    val checked: Int = 0,
    val confirmed: Int = 0,
    val expired: Int = 0,
    val held: Int = 0,
    val queryFailed: Int = 0,
    val errors: Int = 0,
) {
    /** A soma de duas execuções (o job verifica as vendas e as pré-autorizações). */
    operator fun plus(other: TerminalCheckRun) =
        TerminalCheckRun(
            checked + other.checked,
            confirmed + other.confirmed,
            expired + other.expired,
            held + other.held,
            queryFailed + other.queryFailed,
            errors + other.errors,
        )
}

/**
 * A verificação da operação de terminal Smart POS pela consulta ao provedor (D5 a D8 da E18 do M7), **o único caminho
 * que confirma**: o job `payments-terminal-checks` a repete pela cadência ([checkDue]) e o aviso do webhook (E22) só a
 * antecipa. Roda **fora de transação** (o provedor nunca é chamado dentro de uma): lê a intenção, a operação e o
 * pedido, consulta `terminals(provedor da intenção).operation(id da order)` e aplica o que a order diz, cada mudança na
 * sua transação.
 *
 * - A order só vale se casa com a intenção: o id gravado, a nossa referência, o terminal gravado e o valor (da order e
 *   do pagamento) iguais ao da intenção; senão nada é gravado e a intenção fica segura ([TerminalHoldReason.MISMATCH]).
 *   A última situação da order que casa fica gravada na operação.
 * - Aprovada: a venda na `card_transaction` pelo [CardPayments.recordProviderApproval] (`RECORDED` com a intenção
 *   `PENDING`, `DISCREPANCY` com ela já final); recusada ou cancelada com a intenção `PENDING`: a intenção falha com
 *   `SMART_POS_DECLINED` ou `SMART_POS_CANCELED`; pendente além da validade mais a margem
 *   (`zeny.payments.smart-pos.expiry-grace`): vence ([ExpiryProof.NotPaid]).
 * - Resposta que não se entende (`UNKNOWN_OUTCOME`): nada gravado; a intenção segue consultada na cadência máxima, sem
 *   vencer, e só fica segura ([TerminalHoldReason.UNKNOWN_STATE]) ao fim da janela: a pendente depois da validade
 *   mais a `late-notice-window`; a vencida ou a confirmada a partir de dois intervalos da cadência máxima antes do
 *   fim da janela do aviso tardio.
 * - Pedido nunca marcado nem enviado e vencido além da margem: vence sem consultar ([ExpiryProof.NeverSent]). Marcado
 *   e nunca `SENT`, além da margem e com a marca no ambiente atual: busca a order pela referência; nenhuma prova que
 *   não existe ([ExpiryProof.NotFound]); exatamente uma que casa é gravada no pedido (pela conciliação do
 *   [PaymentRequestSender]) e aplicada como a consulta (a que o pedido esgotado ou dispensado não consegue gravar
 *   segura a intenção, [TerminalHoldReason.ORDER_NOT_RECORDED]); duas, ou uma que não casa, esperam, e com o pedido
 *   esgotado ou dispensado seguram a intenção do mesmo modo; a busca que não se entende segue a regra da resposta
 *   desconhecida.
 * - Intenção `EXPIRED` com a order enviada e a última vista não final, dentro da `late-notice-window`: segue
 *   consultada (com ou sem aviso, com o polling ligado ou não), e o aprovado vira divergência (RNF-02: o aprovado
 *   tardio não depende do webhook); a order final sem pagamento encerra as consultas.
 * - Intenção `SUCCEEDED` com a order enviada, dentro da `late-notice-window` da confirmação: segue consultada pelo job
 *   na cadência máxima (com ou sem aviso, com o polling ligado ou não), só para achar outro pagamento aprovado na
 *   mesma order, que vira divergência, sem segundo evento; o mesmo pagamento é
 *   [TerminalCheckOutcome.AlreadyConfirmed]. A intenção nunca muda. Depois da janela, para.
 * - Intenção `FAILED` com a order enviada: só a verificação pedida consulta (o job não a escolhe).
 * - Order com reembolso (E24 do M7): na intenção confirmada, a order `REFUNDED` com uma devolução nossa (pedida ou
 *   confirmada) do mesmo valor do reembolso segue como a aprovada (o mesmo pagamento é
 *   [TerminalCheckOutcome.AlreadyConfirmed]); sem ela (reembolso feito fora do servidor), a intenção fica segura
 *   ([TerminalHoldReason.UNKNOWN_STATE]), para a conciliação. Na intenção vencida ou recusada, a order com reembolso e
 *   o pagamento que casa é o aprovado tardio já devolvido no terminal (E39 do M7): a venda `DISCREPANCY` e a
 *   divergência `CARD_APPROVED_AFTER_FINAL`, uma vez. Na pendente, qualquer order com reembolso é a resposta que não
 *   se entende: nunca confirma, e nada é gravado.
 *
 * Depois de cada passo a cadência anda: `checks + 1`, a próxima em `max(30 s, min(idade / 10, 30 min))` (30 min depois
 * de uma resposta que não se entende e na intenção já confirmada), e o aviso pendente limpo se a consulta respondeu.
 * O log leva só o id e o motivo estável, nunca texto do provedor.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da verificação; um passo por caminho
class TerminalOperationChecks(
    private val intents: PaymentIntentStore,
    private val operations: TerminalOperationStore,
    private val requests: PaymentProviderRequestStore,
    private val cards: CardPayments,
    private val confirmations: PaymentConfirmations,
    private val expirations: PaymentIntentService,
    private val sender: PaymentRequestSender,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
    private val refunds: PaymentRefundStore,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }
    private val writes = TransactionTemplate(transactionManager)

    /**
     * Verifica as operações devidas pela cadência (D8), até `zeny.payments.smart-pos.checks.batch-size`, as mais
     * atrasadas primeiro; com `zeny.payments.smart-pos.polling-enabled` falso, só as avisadas, as vencidas e as do
     * aprovado tardio. Cada uma é isolada: uma exceção vai ao log só com as classes, e a cadência dela anda pelo prazo
     * máximo. Recusa uma transação ativa.
     */
    fun checkDue(): TerminalCheckRun {
        requireNoTransaction()
        val smartPos = properties.smartPos
        val now = now()
        val due =
            reads
                .execute {
                    operations.dueChecks(
                        now,
                        smartPos.checks.batchSize,
                        smartPos.pollingEnabled,
                        now - smartPos.lateNoticeWindow,
                    )
                }
        return due.fold(TerminalCheckRun()) { run, intentId -> run.with(isolated(intentId)) }
    }

    /** Verifica a operação de terminal da intenção [intentId] pela consulta ao provedor. Recusa uma transação ativa. */
    fun check(intentId: PaymentIntentId): TerminalCheckOutcome {
        requireNoTransaction()
        val startedAt = now()
        val state = reads.execute { stateOf(intentId) } ?: return TerminalCheckOutcome.NotApplicable
        return when (val step = stepOf(state, startedAt)) {
            is Step.Skip -> skip(state, step, startedAt)
            Step.ExpireUnsent -> expireUnsent(state, startedAt)
            Step.Search -> search(state, startedAt)
            is Step.Consult -> consult(state, step.expiryDue, startedAt)
        }
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A verificação da operação de terminal não pode rodar dentro de uma transação."
        }

    @Suppress("TooGenericExceptionCaught") // cada operação é isolada: a falha de uma não para as demais
    private fun isolated(intentId: PaymentIntentId): TerminalCheckOutcome? =
        try {
            check(intentId)
        } catch (e: RuntimeException) {
            log.warn(
                "Pagamentos: verificação da operação de terminal da intenção {} falhou ({})",
                intentId,
                ExceptionClasses.chain(e),
            )
            postponeAfterError(intentId)
            null
        }

    @Suppress("TooGenericExceptionCaught") // o adiamento é o melhor esforço: a falha só vai ao log
    private fun postponeAfterError(intentId: PaymentIntentId) {
        try {
            val now = now()
            writes.executeWithoutResult { operations.recordCheck(intentId, now, now + MAX_CHECK_DELAY, served = false) }
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: cadência da intenção {} não adiada ({})", intentId, ExceptionClasses.chain(e))
        }
    }

    /** O que a verificação precisa da intenção, da operação e do pedido da order. */
    private data class OperationState(
        val intentId: PaymentIntentId,
        val provider: PaymentProviderCode,
        val status: PaymentIntentStatus,
        val amount: Money,
        val providerReference: String?,
        val createdAt: Instant,
        val expiresAt: Instant?,
        val expiredAt: Instant?,
        val succeededAt: Instant?,
        val operation: TerminalOperationRecord,
        val requestStatus: ProviderRequestStatus,
        val inFlight: Boolean,
        val remoteRef: String?,
        val reference: String,
        val claimedEnvironment: PaymentProviderEnvironment?,
    ) {
        val requestId: UUID get() = operation.requestId

        /** O pedido saiu e a order está gravada. */
        val sent: Boolean get() = requestStatus == ProviderRequestStatus.SENT && remoteRef != null
    }

    private fun stateOf(intentId: PaymentIntentId): OperationState? {
        val intent = intents.intent(intentId)
        val operation = intent?.let { operations.find(intentId) }
        val request = operation?.let { requests.find(it.requestId) }
        if (intent == null || operation == null || request == null) return null
        return OperationState(
            intent.id,
            intent.provider,
            intent.status,
            intent.amount,
            intent.providerReference,
            intent.createdAt,
            intent.expiresAt,
            intent.expiredAt,
            intent.succeededAt,
            operation,
            request.status,
            request.inFlight,
            request.remoteRef,
            request.idempotencyReference,
            request.claimedEnvironment,
        )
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
        state: OperationState,
        now: Instant,
    ): Step =
        when {
            // Segura (a order não casou, ou seguiu desconhecida): nem consulta nem vence, à espera da conciliação.
            state.operation.heldReason != null -> Step.Skip(clearNotice = true, postpone = false)

            state.status == PaymentIntentStatus.PENDING -> pendingStepOf(state, now)

            state.status == PaymentIntentStatus.EXPIRED -> lateStepOf(state, now)

            // Confirmada: dentro da janela, só procura outro pagamento aprovado na mesma order (vira divergência).
            state.status == PaymentIntentStatus.SUCCEEDED -> succeededStepOf(state, now)

            // Recusada: só a verificação pedida chega aqui (o job não a escolhe).
            state.sent -> Step.Consult(expiryDue = false)

            else -> Step.Skip(clearNotice = true, postpone = false)
        }

    private fun pendingStepOf(
        state: OperationState,
        now: Instant,
    ): Step {
        val expiresAt = state.expiresAt ?: return Step.Skip(clearNotice = false, postpone = true)
        val beyondGrace = now >= expiresAt + properties.smartPos.expiryGrace
        return when {
            state.sent -> {
                Step.Consult(expiryDue = beyondGrace)
            }

            state.inFlight -> {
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

    /**
     * O aprovado tardio de uma intenção vencida: consulta só com a order enviada, a última vista não final e dentro da
     * `late-notice-window`. A última nula com a order enviada (gravada pela conciliação depois de vencida) também
     * consulta: a order existe e nenhuma situação dela foi vista.
     */
    private fun lateStepOf(
        state: OperationState,
        now: Instant,
    ): Step {
        val expiredAt = state.expiredAt
        val withinWindow = expiredAt != null && expiredAt >= now - properties.smartPos.lateNoticeWindow
        return if (state.sent && state.operation.lastFinal != true && withinWindow) {
            Step.Consult(expiryDue = false)
        } else {
            Step.Skip(clearNotice = true, postpone = false)
        }
    }

    /** A intenção confirmada segue consultada, na cadência máxima, só dentro da `late-notice-window` da confirmação. */
    private fun succeededStepOf(
        state: OperationState,
        now: Instant,
    ): Step {
        val succeededAt = state.succeededAt
        val withinWindow = succeededAt != null && succeededAt >= now - properties.smartPos.lateNoticeWindow
        return if (state.sent && withinWindow) {
            Step.Consult(expiryDue = false)
        } else {
            Step.Skip(clearNotice = true, postpone = false)
        }
    }

    private fun skip(
        state: OperationState,
        step: Step.Skip,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        if (step.clearNotice) writes.executeWithoutResult { operations.clearRequested(state.intentId, startedAt) }
        if (step.postpone) record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
        return TerminalCheckOutcome.NotApplicable
    }

    private fun expireUnsent(
        state: OperationState,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val outcome = expired(state, ExpiryProof.NeverSent(state.requestId))
        record(state, startedAt, outcome, served = outcome == TerminalCheckOutcome.Expired)
        return outcome
    }

    /** Consulta a order, aplica o que ela diz e faz a cadência andar. */
    private fun consult(
        state: OperationState,
        expiryDue: Boolean,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val terminal = providers.terminals(state.provider)
        val orderId = state.remoteRef
        if (terminal == null || orderId == null) {
            record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
            return TerminalCheckOutcome.NotApplicable
        }
        val outcome = consulted(state, terminal, orderId, expiryDue, startedAt)
        record(state, startedAt, outcome, served = outcome !is TerminalCheckOutcome.QueryFailed)
        return outcome
    }

    /** Consulta a order [orderId] e aplica o que ela diz, sem a cadência (quem chama a grava). */
    private fun consulted(
        state: OperationState,
        terminal: TerminalProvider,
        orderId: String,
        expiryDue: Boolean,
        startedAt: Instant,
    ): TerminalCheckOutcome =
        try {
            observed(state, terminal.operation(orderId, state.requestId.toString()), expiryDue)
        } catch (e: PaymentProviderException) {
            queryFailed(state, e.failure, startedAt)
        }

    /**
     * O pedido marcado e nunca `SENT`, além da margem (D6): busca a order pela referência. Nenhuma prova que não existe
     * e vence; exatamente uma que casa é gravada pela conciliação do pedido e aplicada como a consulta; o resto espera.
     */
    private fun search(
        state: OperationState,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        val terminal = providers.terminals(state.provider)
        if (terminal == null) {
            record(state, startedAt, TerminalCheckOutcome.NotApplicable, served = false)
            return TerminalCheckOutcome.NotApplicable
        }
        val outcome =
            try {
                val found = terminal.operationsByReference(state.reference, state.requestId.toString())
                val matching = found.singleOrNull()?.takeIf { matchesIntent(state, it) }
                when {
                    found.isEmpty() -> {
                        expired(state, ExpiryProof.NotFound(state.requestId))
                    }

                    matching != null -> {
                        foundOrder(state, terminal, matching, startedAt)
                    }

                    else -> {
                        log.warn("Pagamentos: busca da order da intenção {} sem resultado que casa", state.intentId)
                        unmatchedSearch(state)
                    }
                }
            } catch (e: PaymentProviderException) {
                // A busca que não se entende segue a regra da consulta: segura depois da validade mais a janela.
                queryFailed(state, e.failure, startedAt)
            }
        record(state, startedAt, outcome, served = outcome !is TerminalCheckOutcome.QueryFailed)
        return outcome
    }

    /**
     * A busca achou duas orders, ou uma que não casa com a intenção: com o pedido esgotado ou dispensado (nenhuma
     * conciliação o toma mais, e ele não gravou order nenhuma) a intenção fica segura
     * ([TerminalHoldReason.ORDER_NOT_RECORDED]); senão, a verificação seguinte repete a busca. O pedido é relido
     * depois da busca, como em [foundOrder]: um `retry` do operador enquanto ela estava no ar o deixa pendente, e a
     * intenção não fica segura.
     */
    private fun unmatchedSearch(state: OperationState): TerminalCheckOutcome {
        val current = reads.execute { stateOf(state.intentId) } ?: return TerminalCheckOutcome.StillPending
        return if (current.inFlight && current.requestStatus in EXHAUSTED) {
            heldWhileExhausted(current)
        } else {
            TerminalCheckOutcome.StillPending
        }
    }

    /**
     * A busca achou a order: o pedido a grava pela conciliação (a tomada do [PaymentRequestSender], que nunca reenvia
     * para uma intenção vencida) e, gravada, ela é aplicada como a consulta, já vencida além da margem; gravada com
     * outro id (a busca da conciliação achou outra order), é a gravada que se consulta. Se o pedido não a gravou: com
     * ele `FAILED` ou `DISMISSED` e a marca presente (as tentativas se esgotaram ou o pedido foi dispensado, e a
     * conciliação só toma pedido pendente), a order segura a intenção ([TerminalHoldReason.ORDER_NOT_RECORDED]),
     * qualquer que seja a situação dela: a order existe e espera a conciliação; em qualquer outro caso (a conciliação
     * tomada por outra execução, a segunda busca sem prova, o provedor sem conexão), é passageiro e espera a
     * verificação seguinte.
     */
    private fun foundOrder(
        state: OperationState,
        terminal: TerminalProvider,
        order: TerminalOperationStatus,
        startedAt: Instant,
    ): TerminalCheckOutcome {
        sender.send(state.requestId)
        val recorded = reads.execute { stateOf(state.intentId) }
        val recordedId = recorded?.remoteRef
        return when {
            recorded != null && recorded.sent && recordedId == order.orderId -> {
                observed(recorded, order, expiryDue = true)
            }

            recorded != null && recorded.sent && recordedId != null -> {
                consulted(recorded, terminal, recordedId, expiryDue = true, startedAt)
            }

            else -> {
                log.warn("Pagamentos: order da intenção {} achada pela busca e não gravada no pedido", state.intentId)
                // Esgotado ou dispensado com a marca: nenhuma conciliação vai gravar a order, qualquer que seja a
                // situação dela; sem segurar, a verificação ficaria a buscá-la para sempre.
                val exhausted = recorded != null && recorded.inFlight && recorded.requestStatus in EXHAUSTED
                if (exhausted) {
                    heldWhileExhausted(state)
                } else {
                    TerminalCheckOutcome.StillPending
                }
            }
        }
    }

    /**
     * Aplica a order que a consulta devolveu; a que não casa segura a intenção sem gravar mais nada, e a com reembolso
     * numa intenção não confirmada não grava nada.
     */
    @Suppress("ReturnCount") // a order que não casa e a com reembolso fora da venda confirmada são saídas
    private fun observed(
        state: OperationState,
        order: TerminalOperationStatus,
        expiryDue: Boolean,
    ): TerminalCheckOutcome {
        if (order.orderId != state.remoteRef || !matchesIntent(state, order)) {
            return held(state, TerminalHoldReason.MISMATCH)
        }
        // Um reembolso nunca confirma a pendente. Na vencida ou recusada, a order reembolsada com o pagamento que casa
        // prova o aprovado tardio, já devolvido no terminal (E39 do M7, a M-3 da E24): segue para a venda
        // `DISCREPANCY` e a divergência `CARD_APPROVED_AFTER_FINAL`, como a aprovada.
        val lateRefund = order.refund != null && order.payment != null && state.status in FINAL_WITHOUT_SALE
        if (order.refund != null && state.status != PaymentIntentStatus.SUCCEEDED && !lateRefund) {
            return queryFailed(state, ProviderFailure.UNKNOWN_OUTCOME, now())
        }
        writes.executeWithoutResult { operations.recordState(state.intentId, order.state, order.final) }
        return when (order.state) {
            TerminalOperationState.APPROVED -> approved(state, checkNotNull(order.payment))

            TerminalOperationState.PENDING -> stillPending(state, expiryDue)

            TerminalOperationState.DECLINED -> finalWithoutPayment(state, DECLINED_CODE)

            TerminalOperationState.CANCELED -> finalWithoutPayment(state, CANCELED_CODE)

            TerminalOperationState.REFUNDED -> refunded(state, order)

            // A pré-autorização nunca casa com uma venda (matchesIntent); segura por garantia.
            TerminalOperationState.AUTHORIZED -> held(state, TerminalHoldReason.MISMATCH)
        }
    }

    /**
     * A order reembolsada de uma intenção confirmada: com uma devolução nossa (pedida ou confirmada) do valor do
     * reembolso, lida depois da consulta (a devolução é gravada antes de o reembolso sair), é a venda estornada pelo
     * servidor e segue como a aprovada; sem ela, a intenção fica segura ([TerminalHoldReason.UNKNOWN_STATE]).
     */
    private fun refunded(
        state: OperationState,
        order: TerminalOperationStatus,
    ): TerminalCheckOutcome {
        if (state.status in FINAL_WITHOUT_SALE) return approved(state, checkNotNull(order.payment))
        val refund = checkNotNull(order.refund)
        val ours = reads.execute { refunds.committedAmount(state.intentId) } == refund.amount
        return if (ours) approved(state, checkNotNull(order.payment)) else held(state, TerminalHoldReason.UNKNOWN_STATE)
    }

    /**
     * A order é a da intenção: a nossa referência, o terminal gravado, o valor dela na order e no pagamento e a venda
     * (captura automática): a order de pré-autorização (`MANUAL` ou `AUTHORIZED`) nunca casa (D3 da E23 do M7).
     */
    private fun matchesIntent(
        state: OperationState,
        order: TerminalOperationStatus,
    ): Boolean =
        order.externalReference == state.reference &&
            order.terminalRef == state.operation.terminalRef &&
            order.amount == state.amount &&
            order.capture == TerminalCaptureMode.AUTOMATIC &&
            order.state != TerminalOperationState.AUTHORIZED &&
            (order.payment?.amount ?: state.amount) == state.amount

    private fun approved(
        state: OperationState,
        payment: TerminalPayment,
    ): TerminalCheckOutcome =
        when (cards.recordProviderApproval(state.intentId, state.operation.terminalAlias, payment)) {
            ProviderApprovalOutcome.RECORDED -> TerminalCheckOutcome.Confirmed
            ProviderApprovalOutcome.ALREADY_RECORDED -> TerminalCheckOutcome.AlreadyConfirmed
            ProviderApprovalOutcome.DISCREPANCY -> TerminalCheckOutcome.Discrepancy
            ProviderApprovalOutcome.OTHER_INTENT -> held(state, TerminalHoldReason.MISMATCH)
        }

    private fun stillPending(
        state: OperationState,
        expiryDue: Boolean,
    ): TerminalCheckOutcome =
        when {
            state.status != PaymentIntentStatus.PENDING -> TerminalCheckOutcome.NotApplicable
            expiryDue -> expired(state, ExpiryProof.NotPaid)
            else -> TerminalCheckOutcome.StillPending
        }

    /** Recusada ou cancelada: só a intenção ainda pendente falha, pela confirmação de sempre (com trilha e evento). */
    private fun finalWithoutPayment(
        state: OperationState,
        code: String,
    ): TerminalCheckOutcome {
        val reference = state.providerReference
        if (state.status != PaymentIntentStatus.PENDING || reference == null) return TerminalCheckOutcome.NotApplicable
        val confirmation = confirmations.confirm(state.provider, reference, ProviderObservation.Failed(code))
        return if (confirmation == ConfirmationOutcome.Failed) {
            TerminalCheckOutcome.Failed
        } else {
            TerminalCheckOutcome.NotApplicable
        }
    }

    /**
     * A consulta falhou. A resposta que não se entende segura a intenção ([TerminalHoldReason.UNKNOWN_STATE]) quando
     * ela seguiu assim até o fim da janela: a pendente além da validade mais a `late-notice-window`; a vencida ou a
     * confirmada a partir de dois intervalos da cadência máxima antes de a `late-notice-window` do vencimento ou da
     * confirmação acabar ([HOLD_ZONE]): com o job rodando, pelo menos uma consulta cai nessa zona, mesmo com a
     * cadência atrasada pelo próprio job, em vez de a última cair antes dela e a próxima fora da janela, onde o job
     * largaria a intenção sem rastro. O resto só vai ao log, com a falha estável.
     */
    private fun queryFailed(
        state: OperationState,
        failure: ProviderFailure,
        now: Instant,
    ): TerminalCheckOutcome {
        val window = properties.smartPos.lateNoticeWindow
        val holdFrom =
            when (state.status) {
                PaymentIntentStatus.PENDING -> state.expiresAt?.plus(window)
                PaymentIntentStatus.EXPIRED -> state.expiredAt?.plus(window)?.minus(HOLD_ZONE)
                PaymentIntentStatus.SUCCEEDED -> state.succeededAt?.plus(window)?.minus(HOLD_ZONE)
                PaymentIntentStatus.FAILED -> null
            }
        val unknownTooLong = failure == ProviderFailure.UNKNOWN_OUTCOME && holdFrom != null && now >= holdFrom
        if (unknownTooLong) return held(state, TerminalHoldReason.UNKNOWN_STATE)
        log.warn("Pagamentos: consulta da order da intenção {} sem resposta: {}", state.intentId, failure)
        return TerminalCheckOutcome.QueryFailed(failure)
    }

    private fun held(
        state: OperationState,
        reason: TerminalHoldReason,
    ): TerminalCheckOutcome {
        writes.executeWithoutResult { operations.hold(state.intentId, reason) }
        log.warn("Pagamentos: intenção {} segura pela verificação da order: {}", state.intentId, reason)
        return TerminalCheckOutcome.Held(reason)
    }

    /**
     * Segura como [TerminalHoldReason.ORDER_NOT_RECORDED] só se o pedido segue esgotado no momento da escrita (E33 do
     * M7): um `retry` do operador entre a releitura e a escrita o devolve à conciliação, e a intenção espera a
     * verificação seguinte.
     */
    private fun heldWhileExhausted(state: OperationState): TerminalCheckOutcome {
        val wrote =
            writes.execute {
                operations.hold(
                    state.intentId,
                    TerminalHoldReason.ORDER_NOT_RECORDED,
                    exhaustedRequest = state.requestId,
                )
            } == true
        if (!wrote) return TerminalCheckOutcome.StillPending
        log.warn("Pagamentos: intenção {} segura pela verificação da order: ORDER_NOT_RECORDED", state.intentId)
        return TerminalCheckOutcome.Held(TerminalHoldReason.ORDER_NOT_RECORDED)
    }

    /** Vence com a [proof]; se outra verificação mudou a intenção no meio, nada muda. */
    private fun expired(
        state: OperationState,
        proof: ExpiryProof,
    ): TerminalCheckOutcome =
        if (expirations.expire(state.intentId, proof)) {
            sendCancellation(state.intentId)
            TerminalCheckOutcome.Expired
        } else {
            TerminalCheckOutcome.NotApplicable
        }

    /**
     * O cancelamento da order, pedido na transação do vencimento (E24 do M7), sai agora, fora de transação; se não
     * sair, o job dos pedidos o repete com a mesma chave. Sem pedido (a order nunca foi enviada), nada.
     */
    private fun sendCancellation(intentId: PaymentIntentId) {
        requests.findByIntent(intentId, ProviderRequestOperation.CANCEL_TERMINAL_OPERATION)?.let { sender.send(it.id) }
    }

    private fun record(
        state: OperationState,
        startedAt: Instant,
        outcome: TerminalCheckOutcome,
        served: Boolean,
    ) {
        val now = now()
        // A resposta que não se entende e a intenção já confirmada são consultadas só na cadência máxima.
        val longest =
            outcome == TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME) ||
                state.status == PaymentIntentStatus.SUCCEEDED
        val age = Duration.between(state.createdAt, now)
        val delay =
            if (longest) MAX_CHECK_DELAY else maxOf(MIN_CHECK_DELAY, minOf(age.dividedBy(AGE_DIVISOR), MAX_CHECK_DELAY))
        writes.executeWithoutResult { operations.recordCheck(state.intentId, startedAt, now + delay, served) }
    }

    private fun markedInProviderEnvironment(state: OperationState): Boolean =
        state.claimedEnvironment != null && connections.current(state.provider)?.environment == state.claimedEnvironment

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
        /** A cadência (D8): a próxima verificação em `max(30 s, min(idade / 10, 30 min))`, a mesma do Pix. */
        val MIN_CHECK_DELAY: Duration = Duration.ofSeconds(30)
        val MAX_CHECK_DELAY: Duration = Duration.ofMinutes(30)
        const val AGE_DIVISOR = 10L

        /** A zona final da janela em que a resposta desconhecida segura a intenção: duas cadências máximas. */
        val HOLD_ZONE: Duration = MAX_CHECK_DELAY.multipliedBy(2)

        /** A intenção já final sem a venda: o aprovado da order nela é a divergência (D3 da E03 do M7). */
        val FINAL_WITHOUT_SALE = setOf(PaymentIntentStatus.EXPIRED, PaymentIntentStatus.FAILED)

        /** O pedido que nenhuma conciliação toma mais (ela só toma o pendente). */
        val EXHAUSTED = setOf(ProviderRequestStatus.FAILED, ProviderRequestStatus.DISMISSED)

        /** Os códigos estáveis da falha da intenção (nunca o texto do provedor). */
        const val DECLINED_CODE = "SMART_POS_DECLINED"
        const val CANCELED_CODE = "SMART_POS_CANCELED"
    }
}
