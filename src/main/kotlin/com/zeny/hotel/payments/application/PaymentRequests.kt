package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Um pedido ao provedor como o `payments` o mostra: sem a referência idempotente, o id remoto e a tomada (só a marca de
 * escrita em curso, [inFlight]). [lastFailure] é o código estável da última falha.
 */
data class ProviderRequestSummary(
    val id: UUID,
    val operation: ProviderRequestOperation,
    val provider: PaymentProviderCode,
    val intentId: PaymentIntentId,
    val refundId: UUID?,
    val status: ProviderRequestStatus,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val inFlight: Boolean,
    val lastFailure: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val sentAt: Instant?,
)

/** A operação de um pedido ao provedor, como a API a mostra (D7 da E02 do M7). A lista pode crescer. */
enum class PaymentRequestOperationView {
    CREATE_PIX_CHARGE,
    REFUND,
    START_TERMINAL_OPERATION,
    CANCEL_TERMINAL_OPERATION,
    CAPTURE_TERMINAL_AUTHORIZATION,
}

/** A situação de um pedido ao provedor, como a API a mostra (D7 da E02 do M7). A lista pode crescer. */
enum class PaymentRequestStatusView { PENDING, SENT, FAILED, DISMISSED }

/**
 * Um pedido ao provedor como a API o mostra (D7 da E02 do M7): o [ProviderRequestSummary] com as situações em tipos da
 * `application`, sem a referência idempotente nem o id remoto.
 */
data class PaymentRequestView(
    val id: UUID,
    val operation: PaymentRequestOperationView,
    val provider: String,
    val intentId: UUID,
    val refundId: UUID?,
    val status: PaymentRequestStatusView,
    val attempts: Int,
    val nextAttemptAt: Instant,
    val inFlight: Boolean,
    val lastFailure: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val sentAt: Instant?,
)

/** O pedido como a API o mostra. */
fun ProviderRequestSummary.view() =
    PaymentRequestView(
        id = id,
        operation = PaymentRequestOperationView.valueOf(operation.name),
        provider = provider.value,
        intentId = intentId.value,
        refundId = refundId,
        status = PaymentRequestStatusView.valueOf(status.name),
        attempts = attempts,
        nextAttemptAt = nextAttemptAt,
        inFlight = inFlight,
        lastFailure = lastFailure,
        createdAt = createdAt,
        updatedAt = updatedAt,
        sentAt = sentAt,
    )

/**
 * Os pedidos de escrita ao provedor (D7 da E14 do M7): o enfileiramento, na transação de quem cria a intenção ou a
 * devolução, e o tratamento à mão de um pedido que falhou.
 *
 * O enfileiramento deriva o provedor, a referência idempotente e a devolução do que já está gravado; nada vem do
 * chamador além do id. Repetido, inclusive simultâneo, devolve o mesmo pedido (um por recurso). Pedir o que não cabe
 * (intenção do `MANUAL`, não pendente, sem validade ou sem referência gerada pelo servidor; devolução não pedida ou de
 * intenção sem `endToEndId`) é erro de programação: `IllegalArgumentException`.
 *
 * A lista ([list]), o `retry` e o `dismiss` exigem `payments.integration.manage`; os dois últimos só valem para
 * `FAILED` (`409 PAYMENT_REQUEST_INVALID_TRANSITION`); o `retry` preserva a marca de escrita em curso, e a próxima
 * execução concilia antes de qualquer reenvio.
 */
@Service
@Suppress("TooManyFunctions", "LongParameterList") // um enfileiramento por operação; as portas dos pedidos
class PaymentRequests(
    private val requests: PaymentProviderRequestStore,
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val cardAuthorizations: CardAuthorizationStore,
    private val authorization: Authorization,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /** Enfileira a criação da cobrança Pix da intenção [intentId], com o `txid` dela. */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueCharge(intentId: PaymentIntentId): ProviderRequestSummary {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        require(intent.provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem cobrança no provedor" }
        require(intent.status == PaymentIntentStatus.PENDING) { "Cobrança só de intenção pendente" }
        requireNotNull(intent.expiresAt) { "Cobrança só de intenção com validade" }
        val reference = intent.providerReference
        require(reference != null && SERVER_REFERENCE.matches(reference)) {
            "Cobrança só com a referência gerada pelo servidor"
        }
        return enqueue(PaymentProviderRequest.charge(intent.id, intent.provider, reference, now()))
    }

    /**
     * Enfileira o início da operação no terminal da intenção [intentId] (E18 do M7), com a referência dela: um pedido
     * por intenção, e o repetido devolve o mesmo. Pelas mesmas regras da cobrança Pix (intenção pendente, com validade
     * e com referência do servidor); a operação de terminal da intenção é gravada antes, pela mesma transação.
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueTerminalOperation(intentId: PaymentIntentId): ProviderRequestSummary {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        require(intent.provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem operação no terminal" }
        require(intent.status == PaymentIntentStatus.PENDING) { "Operação no terminal só de intenção pendente" }
        requireNotNull(intent.expiresAt) { "Operação no terminal só de intenção com validade" }
        val reference = intent.providerReference
        require(reference != null && SERVER_REFERENCE.matches(reference)) {
            "Operação no terminal só com a referência gerada pelo servidor"
        }
        return enqueue(PaymentProviderRequest.terminalOperation(intent.id, intent.provider, reference, now()))
    }

    /**
     * Enfileira o início da order de pré-autorização no terminal da pré-autorização [authorizationId] (E23 do M7), do
     * [provider] de cartão escolhido: um pedido por pré-autorização (o repetido devolve o mesmo), com uma referência
     * idempotente nova do servidor (o `external_reference` e a chave da order). Só da pré-autorização Smart POS ainda
     * `PENDING`; senão, erro de programação (`IllegalArgumentException`). Não é da API de pedidos (D5 da E23): devolve
     * o id para quem chama enviá-lo depois do commit, fora da transação.
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueTerminalAuthorization(
        authorizationId: CardAuthorizationId,
        provider: PaymentProviderCode,
    ): UUID {
        val authorization =
            requireNotNull(cardAuthorizations.find(authorizationId)) { "Pré-autorização $authorizationId inexistente" }
        require(authorization.mode == CardMode.SMART_POS) { "O TEF não tem order de pré-autorização" }
        require(authorization.status == CardAuthorizationStatus.PENDING) {
            "Order de pré-autorização só de pré-autorização pendente"
        }
        require(provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem operação no terminal" }
        requests.findByAuthorization(authorization.id, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION)?.let {
            audit.noChanges()
            return it.id
        }
        val reference = PaymentIdentifiers.newServerReference()
        return record(PaymentProviderRequest.terminalAuthorization(authorization.id, provider, reference, now())).id
    }

    /**
     * Enfileira a captura, no terminal, da order de pré-autorização pela intenção de captura [intentId] (D3 da E26 do
     * M7), com a referência dela (gerada pelo servidor, a chave idempotente da captura): um pedido por intenção, e o
     * repetido devolve o mesmo. Só da intenção `PENDING`, com validade, ligada a uma pré-autorização e de um provedor
     * integrado que não é o `TEF`; senão, erro de programação (`IllegalArgumentException`). Não é da API de pedidos da
     * pré-autorização: devolve o id para quem chama enviá-lo depois do commit, fora da transação.
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueTerminalCapture(intentId: PaymentIntentId): UUID {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        requireNotNull(intent.cardAuthorizationId) { "Captura no terminal só de intenção ligada a pré-autorização" }
        require(intent.provider != PaymentProviderCode.MANUAL && intent.provider != PaymentProviderCode.TEF) {
            "Captura no terminal só de provedor integrado"
        }
        require(intent.status == PaymentIntentStatus.PENDING) { "Captura no terminal só de intenção pendente" }
        requireNotNull(intent.expiresAt) { "Captura no terminal só de intenção com validade" }
        val reference = intent.providerReference
        require(reference != null && SERVER_REFERENCE.matches(reference)) {
            "Captura no terminal só com a referência gerada pelo servidor"
        }
        return record(PaymentProviderRequest.terminalCapture(intent.id, intent.provider, reference, now())).id
    }

    /**
     * Enfileira o cancelamento, no terminal, da order da intenção [intentId] (E24 do M7): um por intenção, com uma
     * referência idempotente nova do servidor, e só quando o pedido da order já foi enviado (`SENT`). Devolve o id do
     * pedido novo, para quem chama enviá-lo logo depois do commit, fora da transação; `null` se a intenção não tem
     * order enviada ou o cancelamento já foi pedido (o repetido é no-op).
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueTerminalCancel(intentId: PaymentIntentId): UUID? {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        require(intent.provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem operação no terminal" }
        val sent =
            requests.findByIntent(intentId, ProviderRequestOperation.START_TERMINAL_OPERATION)?.status ==
                ProviderRequestStatus.SENT
        if (!sent || requests.findByIntent(intentId, ProviderRequestOperation.CANCEL_TERMINAL_OPERATION) != null) {
            audit.noChanges()
            return null
        }
        val reference = PaymentIdentifiers.newServerReference()
        return enqueue(PaymentProviderRequest.terminalCancel(intent.id, intent.provider, reference, now())).id
    }

    /**
     * Enfileira o cancelamento, no terminal, da order da pré-autorização [authorizationId] (E23 do M7, D8): um por
     * pré-autorização, com uma referência idempotente nova do servidor, e só quando o pedido de início já foi enviado
     * (`SENT`). Devolve o id do pedido novo, para quem chama enviá-lo logo depois do commit, fora da transação; `null`
     * se a pré-autorização não tem order enviada ou o cancelamento já foi pedido (o repetido é no-op).
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueTerminalAuthorizationCancel(authorizationId: CardAuthorizationId): UUID? {
        val start = requests.findByAuthorization(authorizationId, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION)
        val asked =
            requests.findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION)
        if (start == null || start.status != ProviderRequestStatus.SENT || asked != null) {
            audit.noChanges()
            return null
        }
        val reference = PaymentIdentifiers.newServerReference()
        return record(
            PaymentProviderRequest.terminalAuthorizationCancel(authorizationId, start.provider, reference, now()),
        ).id
    }

    /**
     * Enfileira a devolução [refundId] (pedida), contra a intenção dela, com a referência da devolução: um Pix recebido
     * (com `endToEndId`) ou uma venda Smart POS com a order enviada (E24 do M7).
     */
    @Audited(PaymentsAudit.ENQUEUE_REQUEST)
    @Transactional
    fun enqueueRefund(refundId: UUID): ProviderRequestSummary {
        val refund = requireNotNull(refunds.refund(refundId)) { "Devolução $refundId inexistente" }
        require(refund.status == PaymentRefundStatus.REQUESTED) { "Só uma devolução pedida vai ao provedor" }
        val intent =
            checkNotNull(intents.intent(refund.intentId)) { "Intenção de pagamento ${refund.intentId} inexistente" }
        require(intent.endToEndId != null || intents.terminalOrder(intent.id)?.orderId != null) {
            "Devolução só de intenção com endToEndId ou com a order Smart POS enviada"
        }
        return enqueue(PaymentProviderRequest.refund(intent.id, refund.id, intent.provider, refund.reference, now()))
    }

    /**
     * Uma página dos pedidos (D7 da E02 do M7), por id crescente (UUIDv7: do mais antigo ao mais novo); o cursor é o id
     * do último devolvido. Com [status], só os nessa situação.
     */
    @Transactional(readOnly = true)
    fun list(
        status: PaymentRequestStatusView?,
        page: PageParams,
    ): CursorPage<PaymentRequestView> {
        authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        val rows = requests.page(status?.let { ProviderRequestStatus.valueOf(it.name) }, after, page.limit + 1)
        return CursorPage
            .fromRows(rows, page.limit) { PageCursor.of(it.id.toString()) }
            .map { it.summary().view() }
    }

    /** Volta um pedido `FAILED` à fila, sem tentativas e com a marca, se houver. */
    @Audited(PaymentsAudit.RETRY_REQUEST)
    @Transactional
    fun retry(id: UUID): ProviderRequestSummary = change(id) { retry(now()) }

    /** Encerra à mão um pedido `FAILED`. */
    @Audited(PaymentsAudit.DISMISS_REQUEST)
    @Transactional
    fun dismiss(id: UUID): ProviderRequestSummary = change(id) { dismiss(now()) }

    private fun enqueue(candidate: PaymentProviderRequest): ProviderRequestSummary = record(candidate).summary()

    private fun record(candidate: PaymentProviderRequest): PaymentProviderRequest {
        val stored = requests.recordIfAbsent(candidate)
        if (stored.id == candidate.id) {
            audit.created(PaymentsAudit.PROVIDER_REQUEST, stored.id) { stored.auditState() }
        } else {
            audit.noChanges()
        }
        return stored
    }

    private fun change(
        id: UUID,
        transition: PaymentProviderRequest.() -> Unit,
    ): ProviderRequestSummary {
        authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)
        val request =
            // O pedido da pré-autorização não é desta API (D5 da E23 do M7): responde como inexistente.
            requests.findForUpdate(id)?.takeIf { it.paymentIntentId != null }
                ?: throw NotFoundException(
                    PaymentsErrorCodes.PAYMENT_REQUEST_NOT_FOUND,
                    "Pedido ao provedor de pagamento não encontrado.",
                )
        audit.track(PaymentsAudit.PROVIDER_REQUEST, id) { request.auditState() }
        request.transition()
        requests.save(request)
        return request.summary()
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun PaymentProviderRequest.summary() =
        ProviderRequestSummary(
            id = id,
            operation = operation,
            provider = provider,
            intentId = checkNotNull(paymentIntentId) { "Pedido $id sem intenção" },
            refundId = refundId,
            status = status,
            attempts = attempts,
            nextAttemptAt = nextAttemptAt,
            inFlight = inFlight,
            lastFailure = lastFailure,
            createdAt = createdAt,
            updatedAt = updatedAt,
            sentAt = sentAt,
        )

    private companion object {
        val SERVER_REFERENCE = Regex("^[a-z]{${PaymentIdentifiers.SERVER_REFERENCE_LENGTH}}$")
    }
}

/**
 * Os pedidos ao provedor (D1 e D3 da E14 do M7). Os compare-and-set da tomada ([tryClaimWrite],
 * [tryClaimReconciliation], [renewForResend]) rodam cada um em transação própria e devolvem o `claim_token` novo, ou
 * `null` se o pedido não estava nas condições; os demais entram na transação de quem chama.
 */
@Suppress("TooManyFunctions") // uma consulta ou compare-and-set por método
interface PaymentProviderRequestStore {
    /**
     * Grava o pedido se o recurso ainda não tem um (`INSERT … ON CONFLICT DO NOTHING`) e devolve o gravado: o novo ou o
     * que já existia, relido pela chave `(provider, operation, idempotency_reference)`. Dois simultâneos do mesmo
     * recurso dão o mesmo pedido.
     */
    fun recordIfAbsent(request: PaymentProviderRequest): PaymentProviderRequest

    /** O pedido sem trava; `null` se não existe. */
    fun find(id: UUID): PaymentProviderRequest?

    /** O pedido da [operation] da intenção, sem trava; `null` se não há (só as operações de um por intenção). */
    fun findByIntent(
        intentId: PaymentIntentId,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest?

    /** O pedido da [operation] da pré-autorização [authorizationId], sem trava; `null` se não há (E23 do M7). */
    fun findByAuthorization(
        authorizationId: CardAuthorizationId,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest?

    /**
     * Até [limit] pedidos com id maior que [after] (todos, sem ele), por id; com [status], só os nessa situação. Só os
     * pedidos de intenção: os da pré-autorização ficam fora (D5 da E23 do M7).
     */
    fun page(
        status: ProviderRequestStatus?,
        after: UUID?,
        limit: Int,
    ): List<PaymentProviderRequest>

    /**
     * Até [limit] pedidos com dono pré-autorização e id maior que [after] (todos, sem ele), por id; com [status], só os
     * nessa situação (D7 da E26 do M7).
     */
    fun pageByAuthorization(
        status: ProviderRequestStatus?,
        after: UUID?,
        limit: Int,
    ): List<PaymentProviderRequest>

    /** O pedido com a linha travada (`SELECT … FOR UPDATE`), relido do banco; `null` se não existe. */
    fun findForUpdate(id: UUID): PaymentProviderRequest?

    fun save(request: PaymentProviderRequest)

    /**
     * Toma o pedido para a escrita: grava a marca, o ambiente e o prazo [until], só se ele está pendente, sem marca e
     * já devido em [now].
     */
    fun tryClaimWrite(
        id: UUID,
        now: Instant,
        until: Instant,
        environment: PaymentProviderEnvironment,
    ): UUID?

    /**
     * Toma o pedido para a conciliação: grava o prazo [until], só se ele está pendente, com a marca, sem prazo
     * vigente em [now] e já devido.
     */
    fun tryClaimReconciliation(
        id: UUID,
        now: Instant,
        until: Instant,
    ): UUID?

    /**
     * Renova a tomada para o reenvio (a consulta provou que nada existe): novo token, o prazo [until] e o ambiente da
     * conexão, só com o [token] vigente e o pedido pendente.
     */
    fun renewForResend(
        id: UUID,
        token: UUID,
        until: Instant,
        environment: PaymentProviderEnvironment,
    ): UUID?

    /**
     * Os pendentes devidos em [now] e sem prazo vigente, por próxima tentativa e criação, até [limit]; com
     * [providers], só os deles (o envio só pede os provedores com conexão, para os de um provedor desligado não
     * ocuparem o lote).
     */
    fun dueIds(
        now: Instant,
        limit: Int,
        providers: Collection<PaymentProviderCode>? = null,
    ): List<UUID>

    /**
     * As contagens dos pedidos do [provider] por situação e com a marca de escrita em curso (só `PENDING` e `FAILED`:
     * um `DISMISSED` com a marca é abandono).
     */
    fun countByStatus(provider: PaymentProviderCode): ProviderRequestCounts
}

/**
 * Quantos pedidos de um provedor há em cada situação, e quantos `PENDING` ou `FAILED` com a marca de escrita em curso
 * ([inFlight]).
 */
data class ProviderRequestCounts(
    val pending: Long,
    val sent: Long,
    val failed: Long,
    val dismissed: Long,
    val inFlight: Long,
)
