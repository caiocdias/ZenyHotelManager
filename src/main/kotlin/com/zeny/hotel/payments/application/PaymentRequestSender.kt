package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Por que um pedido não foi enviado nesta execução. */
enum class RequestSkipReason {
    /** O pedido não existe ou não está pendente. */
    NOT_PENDING,

    /** A operação não tem envio nesta versão. */
    NO_HANDLER,

    /** O provedor está desligado ou sem credencial: nada saiu, nenhuma tentativa foi gasta. */
    NOT_CONFIGURED,

    /** Outra execução tomou o pedido para a escrita antes, ou ele ainda não está devido. */
    NOT_CLAIMED,

    /** O pedido tem a marca e um prazo vigente (escrita no ar) ou ainda não está devido. */
    CLAIMED,

    /** O resultado não foi gravado (a tomada se perdeu ou a gravação falhou); só o log o registra. */
    NOT_RECORDED,
}

/** O resultado do envio de um pedido. */
sealed interface RequestSendOutcome {
    data class Sent(
        val remoteRef: String,
    ) : RequestSendOutcome

    data class Retrying(
        val code: String,
        val nextAttemptAt: Instant,
    ) : RequestSendOutcome

    data class Failed(
        val code: String,
    ) : RequestSendOutcome

    data class Skipped(
        val reason: RequestSkipReason,
    ) : RequestSendOutcome
}

/** Quantos pedidos uma execução deixou em cada resultado. */
data class RequestSendRun(
    val sent: Int,
    val retrying: Int,
    val failed: Int,
    val skipped: Int,
)

/**
 * O envio dos pedidos ao provedor de pagamento (D4 da E14 do M7, ARCHITECTURE §12). **Sem transação**: toma o pedido
 * por compare-and-set com prazo (transação própria), chama o provedor pelo [ProviderRequestHandler] da operação e grava
 * o resultado pelo [PaymentRequestRecorder] (transação própria, só com o token da tomada).
 *
 * - Sem conexão do provedor do pedido, nada é tocado.
 * - Pedido sem a marca de escrita em curso: tomada para a escrita e criação com a referência idempotente. A falha
 *   local (dado que falta, capacidade ausente) só é gravada aqui, antes de qualquer chamada, ou depois de a consulta
 *   provar que nada existe: é ela que limpa a marca.
 * - Pedido com a marca: tomada para a conciliação (só com o prazo da escrita anterior vencido) e consulta antes de
 *   qualquer repetição. Achado, `SENT`; provado inexistente, a tomada é renovada e a escrita sai na mesma execução, com
 *   a mesma referência; sem prova (ou com o ambiente da conexão trocado desde a escrita, sem consultar),
 *   `UNKNOWN_OUTCOME` com a marca.
 * - Provedor desligado no meio (`NOT_CONFIGURED`): o prazo é devolvido sem gastar tentativa.
 *
 * Cada pedido é isolado: exceção que não é do provedor conta como `INTERNAL_ERROR` temporária, com a marca, e a
 * gravação do `SENT` que lança também (D3 da E02 do M7); outra falha ao gravar só vai ao log. O log leva o id, a
 * operação, o provedor e a falha, nunca credencial, corpo ou texto do provedor.
 */
@Component
@Suppress("TooManyFunctions", "LongParameterList") // um passo por caminho do envio; as portas do envio
class PaymentRequestSender(
    private val store: PaymentProviderRequestStore,
    private val connections: PaymentProviderConnectionSource,
    private val integrated: IntegratedPaymentProviders,
    private val recorder: PaymentRequestRecorder,
    private val handlers: ProviderRequestHandlers,
    private val clock: Clock,
    private val properties: PaymentsProperties,
) {
    /**
     * Envia o pedido [id] agora, se ele está pendente e devido. Quem o chama logo depois de criar o pedido o faz fora
     * da transação que o criou, depois que ela retorna (nunca de um `afterCommit`).
     */
    fun send(id: UUID): RequestSendOutcome {
        requireNoTransaction()
        return sendOne(id)
    }

    /**
     * Envia os pedidos devidos dos provedores com conexão, até `zeny.payments.requests.batch-size`, por próxima
     * tentativa e criação.
     */
    fun sendDue(): RequestSendRun {
        requireNoTransaction()
        val configured = integrated.codes.filter(::connected)
        val due = store.dueIds(now(), properties.requests.batchSize, configured)
        return due.map(::sendOne).fold(RequestSendRun(0, 0, 0, 0)) { run, outcome -> run.with(outcome) }
    }

    /**
     * O provedor tem conexão nesta execução. A leitura que falha (banco, decifragem) conta como "sem conexão" só para
     * ele, com a classe da exceção no log, e não impede o envio dos outros.
     */
    @Suppress("TooGenericExceptionCaught") // cada provedor é isolado: a falha de um não para os demais
    private fun connected(code: PaymentProviderCode): Boolean =
        try {
            connections.current(code) != null
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: conexão do provedor {} não lida ({})", code.value, e.javaClass.name)
            false
        }

    private fun requireNoTransaction() =
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio ao provedor de pagamento não pode rodar dentro de uma transação."
        }

    @Suppress("TooGenericExceptionCaught") // cada pedido é isolado: a falha de um não para os demais
    private fun sendOne(id: UUID): RequestSendOutcome =
        try {
            attempt(id)
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: envio do pedido {} não gravado ({})", id, e.javaClass.name)
            RequestSendOutcome.Skipped(RequestSkipReason.NOT_RECORDED)
        }

    private fun attempt(id: UUID): RequestSendOutcome {
        val request = store.find(id)?.takeIf { it.status == ProviderRequestStatus.PENDING }
        val handler = request?.let { handlers[it.operation] }
        val connection = handler?.let { connections.current(request.provider) }
        return when {
            request == null -> {
                skipped(RequestSkipReason.NOT_PENDING)
            }

            handler == null -> {
                log.warn("Pagamentos: sem envio para {} ({})", request.operation, id)
                skipped(RequestSkipReason.NO_HANDLER)
            }

            connection == null -> {
                skipped(RequestSkipReason.NOT_CONFIGURED)
            }

            request.inFlight -> {
                reconcile(request, handler, connection)
            }

            else -> {
                store
                    .tryClaimWrite(id, now(), deadline(connection), connection.environment)
                    ?.let { token -> write(request, token, handler) }
                    ?: skipped(RequestSkipReason.NOT_CLAIMED)
            }
        }
    }

    /**
     * A escrita, com a tomada [token] já gravada: nada saiu ainda, ou a consulta provou que nada existe. Só a chamada
     * fica no `try`: uma falha ao gravar o resultado não vira falha da escrita.
     */
    @Suppress("TooGenericExceptionCaught") // exceção fora da porta conta como INTERNAL_ERROR, com a marca
    private fun write(
        request: PaymentProviderRequest,
        token: UUID,
        handler: ProviderRequestHandler,
    ): RequestSendOutcome {
        val call =
            try {
                Result.success(handler.send(request))
            } catch (e: RuntimeException) {
                Result.failure(e)
            }
        return call.fold(
            onSuccess = { recordSent(request, token, it) },
            onFailure = { writeFailed(request, token, it) },
        )
    }

    /**
     * A falha da escrita: a local (antes da chamada) falha sem marca e sem tentativa; a do provedor segue
     * [providerFailed]; outra exceção conta como `INTERNAL_ERROR` temporária, com a marca.
     */
    private fun writeFailed(
        request: PaymentProviderRequest,
        token: UUID,
        error: Throwable,
    ): RequestSendOutcome =
        when (error) {
            is LocalRequestFailure -> {
                logFailure(request, error.code)
                recorded(request.id, recorder.failedLocally(request.id, token, error.code))
            }

            is PaymentProviderException -> {
                providerFailed(request, token, error.failure)
            }

            else -> {
                log.warn(
                    "Pagamentos: envio do pedido {} ({}) falhou com {}",
                    request.id,
                    request.operation,
                    error.javaClass.name,
                )
                failed(request, token, ProviderFailure.INTERNAL_ERROR.name, temporary = true, keepMark = true)
            }
        }

    /**
     * A falha do provedor numa escrita: `NOT_CONFIGURED` devolve o prazo e limpa a marca (nada saiu); `UNAVAILABLE`
     * (conexão recusada ou timeout de conexão) conta a tentativa e limpa a marca; o resto mantém a marca, permanente
     * nos `4xx`.
     */
    private fun providerFailed(
        request: PaymentProviderRequest,
        token: UUID,
        failure: ProviderFailure,
    ): RequestSendOutcome =
        when (failure) {
            ProviderFailure.NOT_CONFIGURED -> {
                released(request, token, clearMark = true)
            }

            ProviderFailure.UNAVAILABLE -> {
                failed(request, token, failure.name, temporary = true, keepMark = false)
            }

            ProviderFailure.VALIDATION,
            ProviderFailure.UNAUTHORIZED,
            ProviderFailure.FORBIDDEN,
            ProviderFailure.NOT_FOUND,
            -> {
                failed(request, token, failure.name, temporary = false, keepMark = true)
            }

            ProviderFailure.SERVER_ERROR, ProviderFailure.UNKNOWN_OUTCOME, ProviderFailure.INTERNAL_ERROR -> {
                failed(request, token, failure.name, temporary = true, keepMark = true)
            }
        }

    /** A conciliação de um pedido com a marca, antes de qualquer repetição. */
    private fun reconcile(
        request: PaymentProviderRequest,
        handler: ProviderRequestHandler,
        connection: PaymentProviderConnection,
    ): RequestSendOutcome =
        store
            .tryClaimReconciliation(request.id, now(), deadline(connection))
            ?.let { token -> reconcileClaimed(request.id, token, handler, connection) }
            ?: skipped(RequestSkipReason.CLAIMED)

    /** Relido com a tomada [token]: o ambiente da marca é o desta tomada. */
    private fun reconcileClaimed(
        id: UUID,
        token: UUID,
        handler: ProviderRequestHandler,
        connection: PaymentProviderConnection,
    ): RequestSendOutcome {
        val claimed = store.find(id)?.takeIf { it.claimToken == token }
        return when {
            claimed == null -> {
                notRecorded(id)
            }

            claimed.claimedEnvironment != connection.environment -> {
                log.info("Pagamentos: pedido {} marcado em outro ambiente; nada é consultado", id)
                unproven(claimed, token)
            }

            else -> {
                settle(claimed, token, handler, connection)
            }
        }
    }

    /** O que a consulta provou decide: `SENT`, reenvio com a mesma referência, ou nada provado. */
    private fun settle(
        claimed: PaymentProviderRequest,
        token: UUID,
        handler: ProviderRequestHandler,
        connection: PaymentProviderConnection,
    ): RequestSendOutcome =
        when (val found = query(claimed, handler)) {
            is Reconciliation.Found -> {
                recordSent(claimed, token, found.result)
            }

            Reconciliation.NotFound -> {
                store
                    .renewForResend(claimed.id, token, deadline(connection), connection.environment)
                    ?.let { renewed -> write(claimed, renewed, handler) }
                    ?: notRecorded(claimed.id)
            }

            Reconciliation.Ambiguous -> {
                unproven(claimed, token)
            }

            null -> {
                released(claimed, token, clearMark = false)
            }
        }

    /**
     * A consulta: `null` se o provedor foi desligado no meio (`NOT_CONFIGURED`). Sem o dado ou a capacidade para
     * consultar, ou com uma exceção fora da porta, nada é provado.
     */
    @Suppress("TooGenericExceptionCaught") // exceção fora da porta não prova nada
    private fun query(
        request: PaymentProviderRequest,
        handler: ProviderRequestHandler,
    ): Reconciliation? =
        try {
            handler.reconcile(request)
        } catch (e: PaymentProviderException) {
            if (e.failure == ProviderFailure.NOT_CONFIGURED) null else Reconciliation.Ambiguous
        } catch (e: LocalRequestFailure) {
            log.warn("Pagamentos: pedido {} ({}) sem consulta possível: {}", request.id, request.operation, e.code)
            Reconciliation.Ambiguous
        } catch (e: RuntimeException) {
            log.warn(
                "Pagamentos: consulta do pedido {} ({}) falhou com {}",
                request.id,
                request.operation,
                e.javaClass.name,
            )
            Reconciliation.Ambiguous
        }

    /**
     * Grava o `SENT` com o [result]. Se a gravação lança (D3 da E02 do M7), conta `INTERNAL_ERROR` temporária, com a
     * marca, numa transação própria: gasta uma tentativa, e o pedido chega a `FAILED` (com alerta) em vez de consultar
     * para sempre. Se essa gravação também lança, o [sendOne] só registra no log.
     */
    @Suppress("TooGenericExceptionCaught") // qualquer falha da gravação conta como INTERNAL_ERROR
    private fun recordSent(
        request: PaymentProviderRequest,
        token: UUID,
        result: ProviderWriteResult,
    ): RequestSendOutcome {
        val applied =
            try {
                recorder.sent(request.id, token, result)
            } catch (e: RuntimeException) {
                log.warn(
                    "Pagamentos: gravação do envio do pedido {} ({}) falhou com {}",
                    request.id,
                    request.operation,
                    e.javaClass.name,
                )
                return failed(request, token, ProviderFailure.INTERNAL_ERROR.name, temporary = true, keepMark = true)
            }
        return recorded(request.id, applied)
    }

    /** Nada foi provado: `UNKNOWN_OUTCOME` temporária, com a marca. */
    private fun unproven(
        request: PaymentProviderRequest,
        token: UUID,
    ) = failed(request, token, ProviderFailure.UNKNOWN_OUTCOME.name, temporary = true, keepMark = true)

    private fun failed(
        request: PaymentProviderRequest,
        token: UUID,
        code: String,
        temporary: Boolean,
        keepMark: Boolean,
    ): RequestSendOutcome {
        logFailure(request, code)
        return recorded(request.id, recorder.failed(request.id, token, code, temporary, keepMark))
    }

    private fun released(
        request: PaymentProviderRequest,
        token: UUID,
        clearMark: Boolean,
    ): RequestSendOutcome {
        log.info(
            "Pagamentos: provedor {} sem configuração; pedido {} fica para depois",
            request.provider.value,
            request.id,
        )
        recorder.released(request.id, token, clearMark)
        return skipped(RequestSkipReason.NOT_CONFIGURED)
    }

    /** O resultado como ficou gravado; `applied` falso (a tomada se perdeu) não grava nada. */
    private fun recorded(
        id: UUID,
        applied: Boolean,
    ): RequestSendOutcome {
        val after = if (applied) store.find(id) else null
        val code = after?.lastFailure.orEmpty()
        return when (after?.status) {
            ProviderRequestStatus.SENT -> RequestSendOutcome.Sent(checkNotNull(after.remoteRef))
            ProviderRequestStatus.PENDING -> RequestSendOutcome.Retrying(code, after.nextAttemptAt)
            ProviderRequestStatus.FAILED -> RequestSendOutcome.Failed(code)
            ProviderRequestStatus.DISMISSED, null -> notRecorded(id)
        }
    }

    private fun notRecorded(id: UUID): RequestSendOutcome {
        log.info("Pagamentos: resultado do pedido {} não gravado (tomada perdida)", id)
        return skipped(RequestSkipReason.NOT_RECORDED)
    }

    private fun logFailure(
        request: PaymentProviderRequest,
        code: String,
    ) {
        log.info(
            "Pagamentos: pedido {} ({}, {}) falhou: {}",
            request.id,
            request.operation,
            request.provider.value,
            code,
        )
    }

    private fun skipped(reason: RequestSkipReason) = RequestSendOutcome.Skipped(reason)

    /** O prazo da tomada: o `HttpClient` encerra a chamada antes dele (D3). */
    private fun deadline(connection: PaymentProviderConnection): Instant =
        now() + connection.connectTimeout + connection.readTimeout + properties.requests.claimMargin

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun RequestSendRun.with(outcome: RequestSendOutcome): RequestSendRun =
        when (outcome) {
            is RequestSendOutcome.Sent -> copy(sent = sent + 1)
            is RequestSendOutcome.Retrying -> copy(retrying = retrying + 1)
            is RequestSendOutcome.Failed -> copy(failed = failed + 1)
            is RequestSendOutcome.Skipped -> copy(skipped = skipped + 1)
        }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PaymentRequestSender::class.java)
    }
}
