package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardIntentRequest
import com.zeny.hotel.payments.CardIntentView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.CardTerminalView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.TerminalOperationRequestStatus
import com.zeny.hotel.payments.TerminalOperationView
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A operação de terminal de uma intenção Smart POS, para gravar (`payments.terminal_operation`): o apelido que o
 * cliente escolheu ([terminalAlias]), o id do terminal no adquirente resolvido agora ([terminalRef]) e a primeira
 * verificação ([nextCheckAt]).
 */
data class NewTerminalOperationRow(
    val intentId: PaymentIntentId,
    val terminalAlias: String,
    val terminalRef: String,
    val nextCheckAt: Instant,
    val createdAt: Instant,
)

/**
 * Por que a verificação segurou a intenção (D5 da E18 do M7): a order não casa com ela ([MISMATCH]: outra referência,
 * outro terminal ou outro valor), a situação seguiu desconhecida até a validade mais a janela do aviso tardio
 * ([UNKNOWN_STATE]), ou a busca achou a order (aprovada ou não) e o pedido não consegue gravá-la, ou achou duas, ou
 * uma que não casa ([ORDER_NOT_RECORDED]: as tentativas se esgotaram ou o pedido foi dispensado, com a marca). A
 * intenção segura sai da verificação automática, não vence e espera a conciliação (E05).
 */
enum class TerminalHoldReason {
    MISMATCH,
    UNKNOWN_STATE,
    ORDER_NOT_RECORDED,
}

/**
 * A operação de terminal de uma intenção como está gravada, com o pedido da order (o `START_TERMINAL_OPERATION`): o
 * apelido, o id do terminal no adquirente gravado na criação (é ele que o envio manda e a verificação confere), o
 * pedido e a situação dele, o aviso pendente ([requestedAt]), a última situação vista da order ([lastState] e
 * [lastFinal], nulos enquanto nenhuma order que casa foi vista), o motivo de estar segura ([heldReason], o gravado)
 * e se ela segura o acerto agora ([held], que a resolução da E29 confirmada ou encerrada sem dinheiro sem dono
 * derruba, D3).
 */
data class TerminalOperationRecord(
    val intentId: PaymentIntentId,
    val terminalAlias: String,
    val terminalRef: String,
    val requestId: UUID,
    val requestStatus: ProviderRequestStatus,
    val requestedAt: Instant?,
    val lastState: TerminalOperationState?,
    val lastFinal: Boolean?,
    val heldReason: TerminalHoldReason?,
    val held: Boolean = heldReason != null,
)

/** As operações de terminal (`payments.terminal_operation`) e a cadência delas, na transação corrente. */
interface TerminalOperationStore {
    /** Grava a operação; uma por intenção (a segunda lança). */
    fun add(row: NewTerminalOperationRow)

    /** A operação da intenção com o pedido dela; `null` se a intenção não tem operação de terminal ou pedido. */
    fun find(intentId: PaymentIntentId): TerminalOperationRecord? = findAll(listOf(intentId))[intentId]

    /** As operações das intenções [intentIds] numa consulta só (E33 do M7); as sem operação ficam de fora. */
    fun findAll(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, TerminalOperationRecord>

    /**
     * As verificações devidas em [now], até [limit], as mais atrasadas primeiro (D8 da E18 do M7), nunca as seguras:
     * as intenções `PENDING` (com [polling] falso, só as avisadas e as já vencidas pela validade), as `EXPIRED` desde
     * [lateSince] com a order enviada e a última vista não final (o aprovado tardio) e as `SUCCEEDED` desde
     * [lateSince] com a order enviada (outro pagamento aprovado na mesma order), com o polling ligado ou não. Sem
     * trava.
     */
    fun dueChecks(
        now: Instant,
        limit: Int,
        polling: Boolean,
        lateSince: Instant,
    ): List<PaymentIntentId>

    /**
     * Uma verificação feita: `checks + 1`, a próxima em [nextCheckAt] e, com [served] (o provedor respondeu), o aviso
     * pendente de até [startedAt] limpo.
     */
    fun recordCheck(
        intentId: PaymentIntentId,
        startedAt: Instant,
        nextCheckAt: Instant,
        served: Boolean,
    )

    /** A última situação da order vista pela consulta (só a que casa com a intenção). */
    fun recordState(
        intentId: PaymentIntentId,
        state: TerminalOperationState,
        final: Boolean,
    )

    /**
     * Segura a intenção pelo [reason]; `false` se ela já estava segura (o primeiro motivo fica) ou, com
     * [exhaustedRequest], se esse pedido já não está esgotado (`FAILED`/`DISMISSED` com a marca) no momento da
     * escrita (E33 do M7).
     */
    fun hold(
        intentId: PaymentIntentId,
        reason: TerminalHoldReason,
        exhaustedRequest: UUID? = null,
    ): Boolean

    /** Limpa o aviso pendente de até [before] (a verificação que não consulta nada não deixa o aviso para sempre). */
    fun clearRequested(
        intentId: PaymentIntentId,
        before: Instant,
    )

    /**
     * O aviso de uma order (o webhook da E22): marca para já a verificação das intenções do [provider] cujo pedido
     * tem a order [orderId] como id remoto, `PENDING`, ou `EXPIRED` ou `SUCCEEDED` há no máximo a
     * `late-notice-window`, nunca as seguras. Devolve as marcadas.
     */
    fun markRequested(
        provider: PaymentProviderCode,
        orderId: String,
        now: Instant,
    ): List<PaymentIntentId>
}

/**
 * O cartão no terminal Smart POS pelo provedor (D2 da E18 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]:
 * [start] cria a intenção pendente do provedor de cartão escolhido, a operação no terminal e o pedido da order na
 * transação de quem chama; [send] envia o pedido fora de transação, pelo [PaymentRequestSender], e relê a operação.
 * Não confere permissão (como o resto da `PaymentsApi`).
 */
@Service
@Suppress("LongParameterList") // as portas da operação de terminal
class TerminalOperations(
    private val intents: PaymentIntentStore,
    private val operations: TerminalOperationStore,
    private val requests: PaymentRequests,
    private val sender: PaymentRequestSender,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
) {
    /**
     * Inicia a intenção Smart POS de [request], com a [validity] (já conferida por quem chama): confere o provedor de
     * cartão escolhido com conexão (senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`) e o apelido (senão `400
     * CARD_TERMINAL_UNKNOWN`, com o campo `terminal`); grava a intenção pendente com a referência do servidor, a
     * operação (com o id do terminal resolvido agora) e o pedido, e nada sai para o provedor. Nos recusados nada é
     * gravado. Roda na transação (e na trilha `payments.card.start`) de [CardPayments.start], que a chama; sem
     * transação ativa, `IllegalStateException` antes de gravar qualquer coisa.
     */
    fun start(
        request: CardIntentRequest,
        validity: Duration,
    ): CardIntentView {
        // A intenção, a operação e o pedido nascem juntos ou nada nasce: só na transação de quem chama.
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "O início da operação de terminal só roda dentro da transação de quem chama."
        }
        require(request.mode == CardMode.SMART_POS) { "Só o cartão Smart POS abre a operação de terminal" }
        val provider = configuredProvider()
        val alias = checkNotNull(request.terminal) { "Smart POS sem terminal" }
        val terminalRef =
            properties.smartPos.terminals[alias]
                ?: throw unknownTerminal()
        val now = now()
        val intent =
            PaymentIntent.start(
                request.purpose,
                request.target,
                request.amount,
                provider,
                currentActor.currentOrNull()?.userId,
                now,
                now + validity,
            )
        intent.markPending(PaymentIdentifiers.newServerReference())
        audit.created(PaymentsAudit.PAYMENT_INTENT, intent.id.value) {
            intent.auditState() + mapOf("mode" to CardMode.SMART_POS.name)
        }
        intents.add(intent)
        intents.flush()
        operations.add(NewTerminalOperationRow(intent.id, alias, terminalRef, now + FIRST_CHECK_DELAY, now))
        requests.enqueueTerminalOperation(intent.id)
        return CardIntentView(
            intent.id,
            intent.amount,
            CardMode.SMART_POS,
            intent.status,
            checkNotNull(intent.expiresAt),
        )
    }

    /** Envia o pedido da operação da intenção [intentId], fora de transação, e devolve a operação relida. */
    fun send(intentId: PaymentIntentId): TerminalOperationView {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da operação de terminal não pode rodar dentro de uma transação."
        }
        val operation = requireNotNull(operations.find(intentId)) { "Intenção $intentId sem operação de terminal" }
        sender.send(operation.requestId)
        return checkNotNull(view(intentId)) { "Operação de terminal da intenção $intentId não relida" }
    }

    /** A operação de terminal da intenção [intentId]; `null` se ela não existe ou não é uma operação de terminal. */
    @Transactional(readOnly = true)
    fun terminalOperation(intentId: PaymentIntentId): TerminalOperationView? = view(intentId)

    /** As operações de [intentIds] como em [terminalOperation], numa consulta (E33 do M7). */
    @Transactional(readOnly = true)
    fun operationsOf(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, TerminalOperationView> =
        operations.findAll(intentIds).mapValues { it.value.view() }

    private fun view(intentId: PaymentIntentId): TerminalOperationView? = operations.find(intentId)?.view()

    private fun TerminalOperationRecord.view() =
        TerminalOperationView(
            intentId = intentId,
            terminal = terminalAlias,
            requestStatus = TerminalOperationRequestStatus.valueOf(requestStatus.name),
            held = held,
        )

    /** Os apelidos dos terminais Smart POS configurados, em ordem; vazia sem provedor de cartão com conexão. */
    fun cardTerminals(): List<CardTerminalView> {
        val code = providers.card()?.code
        if (code == null || connections.current(code) == null) return emptyList()
        return properties.smartPos.terminals.keys
            .sorted()
            .map(::CardTerminalView)
    }

    private fun unknownTerminal(): InvalidInputException {
        val message = "O terminal não está configurado."
        return InvalidInputException(
            PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN,
            message,
            listOf(FieldViolation("terminal", PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN.value, message)),
        )
    }

    private fun configuredProvider(): PaymentProviderCode {
        val code = providers.card()?.code
        if (code == null || connections.current(code) == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED,
                "Não há provedor de cartão configurado e ligado para cobrar no terminal.",
            )
        }
        return code
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /** A primeira verificação da operação pela consulta (D8): a mesma do Pix. */
        val FIRST_CHECK_DELAY: Duration = Duration.ofSeconds(30)
    }
}
