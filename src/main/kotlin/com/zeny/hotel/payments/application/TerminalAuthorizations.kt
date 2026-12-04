package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationTerminalView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.TerminalOperationRequestStatus
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * A linha do terminal de uma pré-autorização Smart POS, para gravar (`payments.terminal_authorization`): o apelido que
 * o cliente escolheu ([terminalAlias]), o id do terminal no adquirente resolvido agora ([terminalRef]) e a primeira
 * verificação ([nextCheckAt]).
 */
data class NewTerminalAuthorizationRow(
    val authorizationId: CardAuthorizationId,
    val terminalAlias: String,
    val terminalRef: String,
    val nextCheckAt: Instant,
    val createdAt: Instant,
)

/**
 * A pré-autorização Smart POS como está gravada, com o pedido da order (o `START_TERMINAL_AUTHORIZATION`): o apelido, o
 * id do terminal no adquirente gravado na criação (é ele que o envio manda e a verificação confere), o pedido e a
 * situação dele, o aviso pendente ([requestedAt]), a última situação vista da order ([lastState] e [lastFinal], nulos
 * enquanto nenhuma order que casa foi vista) e o motivo de estar segura ([heldReason]).
 */
data class TerminalAuthorizationRecord(
    val authorizationId: CardAuthorizationId,
    val terminalAlias: String,
    val terminalRef: String,
    val requestId: UUID,
    val requestStatus: ProviderRequestStatus,
    val requestedAt: Instant?,
    val lastState: TerminalOperationState?,
    val lastFinal: Boolean?,
    val heldReason: TerminalHoldReason?,
)

/** As pré-autorizações Smart POS (`payments.terminal_authorization`) e a cadência delas, na transação corrente. */
interface TerminalAuthorizationStore {
    /** Grava a linha do terminal; uma por pré-autorização (a segunda lança). */
    fun add(row: NewTerminalAuthorizationRow)

    /** A pré-autorização com o pedido dela; `null` se ela não tem linha de terminal (TEF) ou pedido. */
    fun find(authorizationId: CardAuthorizationId): TerminalAuthorizationRecord?

    /**
     * Uma verificação feita: `checks + 1`, a próxima em [nextCheckAt] e, com [served] (o provedor respondeu), o aviso
     * pendente de até [startedAt] limpo.
     */
    fun recordCheck(
        authorizationId: CardAuthorizationId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    )

    /** A última situação da order vista pela consulta (só a que casa com a pré-autorização). */
    fun recordState(
        authorizationId: CardAuthorizationId,
        state: TerminalOperationState,
        final: Boolean,
    )

    /** Limpa o aviso pendente de até [before] (a verificação que não consulta nada não deixa o aviso para sempre). */
    fun clearRequested(
        authorizationId: CardAuthorizationId,
        before: Instant,
    )

    /** Põe a verificação da pré-autorização devida em [at] (a captura pedida agora, E26 do M7). */
    fun scheduleCheck(
        authorizationId: CardAuthorizationId,
        at: Instant,
    )

    /**
     * Segura a pré-autorização pelo [reason]; `false` se ela já estava segura (o primeiro motivo fica) ou, com
     * [exhaustedRequest], se esse pedido já não está esgotado (`FAILED`/`DISMISSED` com a marca) no momento da
     * escrita (E33 do M7).
     */
    fun hold(
        authorizationId: CardAuthorizationId,
        reason: TerminalHoldReason,
        exhaustedRequest: UUID? = null,
    ): Boolean

    /**
     * As verificações devidas em [now], até [limit], as mais atrasadas primeiro, nunca as seguras: as pré-autorizações
     * `PENDING` (com [polling] falso, só as avisadas e as de janela do pedido já passada), as `EXPIRED` desde
     * [lateSince] com a order enviada e a última vista não final (a aprovação tardia) e as `AUTHORIZED` com uma captura
     * pendente (E26 do M7; com [polling] falso, só as avisadas e as de captura vencida além de
     * `zeny.payments.smart-pos.expiry-grace`) ou com a liberação pedida (`PENDING` ou `SENT`; a `FAILED` ou
     * `DISMISSED` só avisada; com [polling] falso, a de pedido anterior à validade mais a margem). Sem trava.
     */
    fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
        lateSince: Instant,
    ): List<CardAuthorizationId>

    /**
     * O aviso de uma order (o webhook): marca para já a verificação das pré-autorizações do [provider] cujo pedido de
     * início tem a order [orderId] como id remoto, `PENDING`, `EXPIRED` há no máximo a `late-notice-window` ou
     * `AUTHORIZED` com uma captura pendente ou a liberação pedida (E26 do M7), nunca as seguras. Devolve as marcadas.
     */
    fun markRequested(
        provider: PaymentProviderCode,
        orderId: String,
        now: Instant,
    ): List<CardAuthorizationId>
}

/** O terminal resolvido do pedido de início: o provedor de cartão, o apelido e o id do terminal no adquirente. */
data class ResolvedTerminal(
    val provider: PaymentProviderCode,
    val alias: String,
    val ref: String,
)

/**
 * A pré-autorização de cartão no terminal Smart POS pelo provedor (D6, D7 e D11 da E23 do M7), atrás da
 * [com.zeny.hotel.payments.PaymentsApi]: [resolve] confere o provedor de cartão e o apelido, [open] grava a linha do
 * terminal e o pedido da order na transação de [CardAuthorizations.start]; [send] envia o pedido fora de transação,
 * pelo [PaymentRequestSender], e relê a leitura do terminal. A captura (E26 do M7): [captureProvider] confere o
 * provedor da pré-autorização, [openCapture] grava o pedido da captura na transação de
 * [CardAuthorizations.startCapture] e [sendCapture] o envia fora de transação. A liberação sem captura (D6 da E26):
 * [openRelease] grava o pedido de cancelamento da order e [sendRelease] o envia. Não confere permissão.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da pré-autorização no terminal
class TerminalAuthorizations(
    private val terminals: TerminalAuthorizationStore,
    private val requests: PaymentRequests,
    private val sender: PaymentRequestSender,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val providerRequests: PaymentProviderRequestStore,
    private val authorizations: CardAuthorizationStore,
) {
    /**
     * O provedor de cartão escolhido com conexão (senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`) e o id do terminal
     * do [alias] (senão `400 CARD_TERMINAL_UNKNOWN`, com o campo `terminal`). Não grava nada.
     */
    fun resolve(alias: String): ResolvedTerminal {
        val code = providers.card()?.code
        if (code == null || connections.current(code) == null) throw providerNotConfigured()
        val ref = properties.smartPos.terminals[alias] ?: throw unknownTerminal()
        return ResolvedTerminal(code, alias, ref)
    }

    /**
     * O provedor da pré-autorização Smart POS [authorizationId] (o do pedido da order, nunca a seleção atual de
     * `zeny.payments.card-provider`: a captura segue quem criou a order, RF-PAG-06), com terminal e conexão; senão
     * `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`. Não grava nada.
     */
    fun captureProvider(authorizationId: CardAuthorizationId): PaymentProviderCode {
        val start =
            requireNotNull(
                providerRequests.findByAuthorization(
                    authorizationId,
                    ProviderRequestOperation.START_TERMINAL_AUTHORIZATION,
                ),
            ) { "Pré-autorização $authorizationId sem pedido da order" }
        val code = start.provider
        if (providers.terminals(code) == null || connections.current(code) == null) throw providerNotConfigured()
        return code
    }

    /** Se a pré-autorização [authorizationId] está segura pela verificação da order. */
    fun held(authorizationId: CardAuthorizationId): Boolean = terminals.find(authorizationId)?.heldReason != null

    /**
     * Grava o pedido da captura da intenção [intentId] (já gravada `PENDING` e ligada à pré-autorização
     * [authorizationId]) e põe a verificação da pré-autorização devida em [now]; nada sai para o provedor. Sem
     * transação ativa, `IllegalStateException` antes de gravar qualquer coisa.
     */
    fun openCapture(
        intentId: PaymentIntentId,
        authorizationId: CardAuthorizationId,
        now: Instant,
    ) {
        // A intenção de captura e o pedido nascem juntos ou nada nasce: só na transação de quem chama.
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "O início da captura no terminal só roda dentro da transação de quem chama."
        }
        requests.enqueueTerminalCapture(intentId)
        terminals.scheduleCheck(authorizationId, now)
    }

    /** Se [authorizationId] tem a liberação pedida (o pedido de cancelamento, qualquer situação). */
    fun releaseRequested(authorizationId: CardAuthorizationId): Boolean =
        providerRequests.findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION) !=
            null

    /**
     * Grava o pedido de cancelamento da order da pré-autorização [authorizationId] (a liberação, D6 da E26 do M7) e
     * põe a verificação dela devida em [now]; nada sai para o provedor. Sem transação ativa,
     * `IllegalStateException` antes
     * de gravar qualquer coisa.
     */
    fun openRelease(
        authorizationId: CardAuthorizationId,
        now: Instant,
    ) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "O pedido da liberação no terminal só roda dentro da transação de quem chama."
        }
        checkNotNull(requests.enqueueTerminalAuthorizationCancel(authorizationId)) {
            "Pré-autorização $authorizationId sem order enviada para liberar"
        }
        terminals.scheduleCheck(authorizationId, now)
    }

    /** Envia o pedido de cancelamento da liberação da pré-autorização [authorizationId], fora de transação. */
    fun sendRelease(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da liberação no terminal não pode rodar dentro de uma transação."
        }
        val request =
            requireNotNull(
                providerRequests.findByAuthorization(
                    authorizationId,
                    ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION,
                ),
            ) { "Pré-autorização $authorizationId sem pedido de liberação" }
        sender.send(request.id)
        return checkNotNull(terminal(authorizationId)) { "Pré-autorização $authorizationId no terminal não relida" }
    }

    /** Envia o pedido da captura da intenção [intentId], fora de transação. */
    fun sendCapture(intentId: PaymentIntentId) {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da captura no terminal não pode rodar dentro de uma transação."
        }
        val request =
            requireNotNull(
                providerRequests.findByIntent(intentId, ProviderRequestOperation.CAPTURE_TERMINAL_AUTHORIZATION),
            ) {
                "Intenção $intentId sem pedido de captura no terminal"
            }
        sender.send(request.id)
    }

    /**
     * Grava a linha do terminal da pré-autorização [authorizationId] (já gravada `PENDING`) e o pedido da order, que só
     * sai depois do commit. Sem transação ativa, `IllegalStateException` antes de gravar qualquer coisa.
     */
    fun open(
        authorizationId: CardAuthorizationId,
        terminal: ResolvedTerminal,
        now: Instant,
    ) {
        // A pré-autorização, a linha do terminal e o pedido nascem juntos ou nada nasce: só na transação de quem chama.
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "O início da pré-autorização no terminal só roda dentro da transação de quem chama."
        }
        terminals.add(
            NewTerminalAuthorizationRow(authorizationId, terminal.alias, terminal.ref, now + FIRST_CHECK_DELAY, now),
        )
        requests.enqueueTerminalAuthorization(authorizationId, terminal.provider)
    }

    /** Envia o pedido da order da pré-autorização [authorizationId], fora de transação, e devolve a leitura relida. */
    fun send(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da pré-autorização no terminal não pode rodar dentro de uma transação."
        }
        val record =
            requireNotNull(terminals.find(authorizationId)) { "Pré-autorização $authorizationId sem terminal" }
        sender.send(record.requestId)
        return checkNotNull(view(authorizationId)) { "Pré-autorização $authorizationId no terminal não relida" }
    }

    /** A leitura do terminal da pré-autorização [authorizationId]; `null` se ela não existe ou é do TEF. */
    @Transactional(readOnly = true)
    fun terminal(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView? = view(authorizationId)

    private fun view(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView? =
        terminals.find(authorizationId)?.let {
            CardAuthorizationTerminalView(
                authorizationId = it.authorizationId,
                terminal = it.terminalAlias,
                requestStatus = TerminalOperationRequestStatus.valueOf(it.requestStatus.name),
                held = it.heldReason != null,
                releaseStatus = releaseStatusOf(authorizationId),
            )
        }

    /** A situação do pedido da liberação; só com a pré-autorização `AUTHORIZED` ou `RELEASED` (nulo senão). */
    private fun releaseStatusOf(authorizationId: CardAuthorizationId): TerminalOperationRequestStatus? {
        val status = authorizations.find(authorizationId)?.status
        if (status != CardAuthorizationStatus.AUTHORIZED && status != CardAuthorizationStatus.RELEASED) return null
        return providerRequests
            .findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION)
            ?.let { TerminalOperationRequestStatus.valueOf(it.status.name) }
    }

    private fun providerNotConfigured() =
        BusinessRuleException(
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED,
            "Não há provedor de cartão configurado e ligado para cobrar no terminal.",
        )

    private fun unknownTerminal(): InvalidInputException {
        val message = "O terminal não está configurado."
        return InvalidInputException(
            PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN,
            message,
            listOf(FieldViolation("terminal", PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN.value, message)),
        )
    }

    private companion object {
        /** A primeira verificação da order pela consulta (D8): a mesma da venda e do Pix. */
        val FIRST_CHECK_DELAY: Duration = Duration.ofSeconds(30)
    }
}
