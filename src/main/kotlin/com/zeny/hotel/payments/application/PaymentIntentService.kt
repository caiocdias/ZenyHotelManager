package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationRequest
import com.zeny.hotel.payments.CardAuthorizationTerminalView
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardIntentRequest
import com.zeny.hotel.payments.CardIntentView
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.CardTerminalView
import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.CardTransactionView
import com.zeny.hotel.payments.NewCardToken
import com.zeny.hotel.payments.NewPaymentIntent
import com.zeny.hotel.payments.PaymentFailed
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentIntentSummary
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PixChargeRequest
import com.zeny.hotel.payments.PixChargeView
import com.zeny.hotel.payments.RefundSupport
import com.zeny.hotel.payments.RefundView
import com.zeny.hotel.payments.TerminalOperationView
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.Money
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** As intenções de pagamento na transação corrente. */
@Suppress("TooManyFunctions") // a porta inteira da intenção: leituras (uma e em lote), travas e buscas por referência
interface PaymentIntentStore {
    fun intent(id: PaymentIntentId): PaymentIntent?

    /** A intenção com a linha travada (`SELECT … FOR UPDATE`), relida do banco; `null` se não existe. */
    fun intentForUpdate(id: PaymentIntentId): PaymentIntent?

    /**
     * A intenção de um provedor integrado pela referência dele (a chave de confirmação, única fora do `MANUAL`), com a
     * linha travada; `null` se não existe.
     */
    fun intentForConfirmation(
        provider: PaymentProviderCode,
        providerReference: String,
    ): PaymentIntent?

    /**
     * Se outra intenção, que não a [except], já foi confirmada com o [endToEndId] (D8 da E02 do M7): um pagamento Pix
     * prova uma intenção só.
     */
    fun endToEndIdUsedByAnother(
        endToEndId: String,
        except: PaymentIntentId,
    ): Boolean

    /**
     * Até [limit] intenções do provedor `TEF`, `PENDING` e com a validade passada em [now], as mais vencidas primeiro
     * (a seleção do job `payments-tef-expiry`, D3 da E03 do M7). Sem trava: quem expira trava e confere de novo.
     */
    fun overdueTefIntents(
        now: Instant,
        limit: Int,
    ): List<PaymentIntentId>

    /**
     * A intenção de captura mais recente da pré-autorização [authorizationId] (`payment_intent.card_authorization_id`,
     * E19 do M7), lida do banco; `null` se ela nunca teve captura. Sem trava: quem decide por ela trava a
     * pré-autorização.
     */
    fun latestCaptureOf(authorizationId: CardAuthorizationId): PaymentIntent?

    /** A soma das devoluções confirmadas da intenção (zero se nenhuma). */
    fun refundedAmount(id: PaymentIntentId): Money = refundedAmounts(listOf(id))[id] ?: Money.ZERO

    /** As somas das devoluções confirmadas das intenções de [ids] que têm alguma, numa consulta só (E33 do M7). */
    fun refundedAmounts(ids: Collection<PaymentIntentId>): Map<PaymentIntentId, Money>

    /** As intenções de [ids] sem trava, numa consulta só (E33 do M7); as inexistentes ficam de fora. */
    fun intents(ids: Collection<PaymentIntentId>): List<PaymentIntent>

    /**
     * A order Smart POS da intenção [id] (E24 do M7), sem trava; `null` se a intenção não é Smart POS (não tem operação
     * de terminal).
     */
    fun terminalOrder(id: PaymentIntentId): IntentTerminalOrder?

    fun add(intent: PaymentIntent)

    fun flush()
}

/**
 * A order Smart POS de uma intenção: o id dela no adquirente, se a order foi enviada ([orderId], o id remoto do pedido
 * `START_TERMINAL_OPERATION` `SENT`), se a intenção está segura pela verificação da order ([held]) e se a resolução da
 * intenção segura já final registrou o dinheiro devolvido fora do servidor ([returnedOutside], E40 do M7: a order já
 * foi reembolsada no terminal, e o estorno integrado não pode sair de novo).
 */
data class IntentTerminalOrder(
    val orderId: String?,
    val held: Boolean,
    val returnedOutside: Boolean = false,
)

/**
 * A prova de que uma intenção pendente venceu sem pagamento (D4 da E02 do M7): sem ela, nada vence. A margem
 * (`zeny.payments.pix.expiry-grace`) é conferida por quem verifica; aqui, só a validade.
 */
sealed interface ExpiryProof {
    /**
     * A validade passou e não há provedor a consultar (o cartão TEF, D3 da E03 do M7): vale só para a intenção do
     * provedor `TEF`, que o job `payments-tef-expiry` vence; para qualquer outra, nada vence.
     */
    data object ValidityPassed : ExpiryProof

    /** A consulta ao provedor disse que a cobrança existe e segue sem pagamento. */
    data object NotPaid : ExpiryProof

    /**
     * O pedido [requestId] da cobrança nunca saiu: sem a marca de escrita em curso e nunca `SENT`, conferido sob a
     * trava da linha dele (o envio que tomar depois cai no `REQUEST_INVALID`, porque a intenção não está pendente).
     */
    data class NeverSent(
        val requestId: UUID,
    ) : ExpiryProof

    /**
     * O pedido [requestId], marcado e nunca `SENT`, e a consulta provou que a cobrança não existe no provedor (`404` do
     * recurso consultado); vale só sem tomada vigente do pedido (nenhuma escrita no ar) e com a marca no ambiente da
     * conexão vigente (a consulta noutro ambiente não prova nada).
     */
    data class NotFound(
        val requestId: UUID,
    ) : ExpiryProof
}

/**
 * A [PaymentsApi] (H1 do M3): grava a intenção pendente, submete-a ao provedor e aplica o resultado; confirmada,
 * publica [PaymentSucceeded] na transação (o outbox o entrega depois do commit). A cobrança Pix é delegada ao
 * [PaymentPixCharges] (E02 do M7), a devolução de um Pix recebido ao [PaymentRefundOrders] (E16 do M7), o estorno TEF
 * ao [TefRefunds] e o reporte dele ao [TefRefundReports] (E25 do M7), o cartão TEF ao [CardPayments] (E03 do M7), o
 * token de cartão para garantia ao [CardTokens] (E20 do M7), a pré-autorização de cartão ao [CardAuthorizations] (E19
 * do M7), e o vencimento com prova ([expire]) é chamado pela verificação da cobrança. Sem conferir permissão; auditada.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da intenção; a cobrança Pix e a devolução delegadas
class PaymentIntentService(
    private val store: PaymentIntentStore,
    private val providers: PaymentProviders,
    private val events: ApplicationEventPublisher,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
    private val pixCharges: PaymentPixCharges,
    private val requests: PaymentProviderRequestStore,
    private val connections: PaymentProviderConnectionSource,
    private val refundOrders: PaymentRefundOrders,
    private val cardPayments: CardPayments,
    private val terminalOperations: TerminalOperations,
    private val tokens: CardTokens,
    private val cardAuthorizations: CardAuthorizations,
    private val terminalAuthorizations: TerminalAuthorizations,
    private val providerRequests: PaymentRequests,
    private val tefRefunds: TefRefunds,
    private val tefRefundReports: TefRefundReports,
    private val paymentRefunds: PaymentRefunds,
) : PaymentsApi {
    @Audited(PaymentsAudit.START_INTENT)
    @Transactional
    override fun start(intent: NewPaymentIntent): PaymentIntentSummary {
        // O TEF só abre por startCardIntent (a chave de ligar e a validade); aqui, erro de programação.
        require(intent.provider != PaymentProviderCode.TEF) { "O provedor TEF só abre por startCardIntent" }
        val provider = providers.of(intent.provider)
        val reference = PaymentIntent.reference(intent.reference)
        val created =
            PaymentIntent.start(
                intent.purpose,
                intent.target,
                intent.amount,
                intent.provider,
                currentActor.currentOrNull()?.userId,
                now(),
                intent.expiresAt,
            )
        audit.created(PaymentsAudit.PAYMENT_INTENT, created.id.value) { created.auditState() }
        store.add(created)
        when (val outcome = provider.start(created, reference)) {
            is ProviderOutcome.Succeeded -> {
                if (created.markSucceeded(outcome.reference, now())) events.publishEvent(created.succeeded())
            }

            is ProviderOutcome.Pending -> {
                created.markPending(outcome.reference)
            }

            is ProviderOutcome.Failed -> {
                if (created.markFailed(outcome.code, now())) events.publishEvent(created.failed())
            }
        }
        store.flush()
        return created.summary(Money.ZERO)
    }

    @Transactional(readOnly = true)
    override fun intent(id: PaymentIntentId): PaymentIntentSummary? =
        store.intent(id)?.let { it.summary(store.refundedAmount(it.id)) }

    @Transactional(readOnly = true)
    override fun intents(ids: Collection<PaymentIntentId>): Map<PaymentIntentId, PaymentIntentSummary> {
        val found = store.intents(ids)
        val refunded = store.refundedAmounts(found.map { it.id })
        return found.associate { it.id to it.summary(refunded[it.id] ?: Money.ZERO) }
    }

    /**
     * Vence a intenção [intentId] sem pagamento, com a [proof] (D4 da E02 do M7; ator: o sistema). Só a pendente com a
     * validade já passada vence; senão (inclusive confirmada ou vencida por outra verificação no meio), nada muda e a
     * resposta é `false`. Com a prova pelo pedido, trava antes a linha do pedido e depois a da intenção (a ordem do
     * envio, que grava o pedido e só depois toca a intenção) e confere que ele ainda não saiu.
     */
    @Audited(PaymentsAudit.EXPIRE_INTENT)
    @Transactional
    fun expire(
        intentId: PaymentIntentId,
        proof: ExpiryProof,
    ): Boolean {
        val now = now()
        val intent = if (requestAllows(proof, now)) store.intentForUpdate(intentId) else null
        if (intent == null || !intent.expirableAt(now) || !proofFits(proof, intent)) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intent.expire(now)
        store.flush()
        // A order Smart POS que a consulta ainda viu pendente é cancelada no terminal (E24 do M7): o pedido entra na
        // mesma transação e quem verifica o envia depois do commit. Sem order enviada (Pix, ou nunca enviada), nada.
        if (proof == ExpiryProof.NotPaid) providerRequests.enqueueTerminalCancel(intentId)
        return true
    }

    /**
     * A marca é do ambiente da conexão vigente: só aí o `404` da consulta (que sai sempre na conexão vigente) prova
     * que a cobrança não existe. Marca de outro ambiente, ou provedor sem conexão: sem prova.
     */
    private fun markedInCurrentEnvironment(
        provider: PaymentProviderCode,
        marked: PaymentProviderEnvironment?,
    ): Boolean = marked != null && connections.current(provider)?.environment == marked

    /** A prova da validade passada só vale para o TEF: um provedor que se consulta só vence pela consulta. */
    private fun proofFits(
        proof: ExpiryProof,
        intent: PaymentIntent,
    ): Boolean = proof != ExpiryProof.ValidityPassed || intent.provider == PaymentProviderCode.TEF

    /** Pendente e com a validade já passada em [now]. */
    private fun PaymentIntent.expirableAt(now: Instant): Boolean =
        status == PaymentIntentStatus.PENDING && expiresAt.let { it != null && now >= it }

    /** O pedido da prova ainda não saiu (lido com a linha travada); a prova pela consulta não depende dele. */
    private fun requestAllows(
        proof: ExpiryProof,
        now: Instant,
    ): Boolean =
        when (proof) {
            ExpiryProof.NotPaid, ExpiryProof.ValidityPassed -> {
                true
            }

            is ExpiryProof.NeverSent -> {
                requests.findForUpdate(proof.requestId)?.let {
                    it.status != ProviderRequestStatus.SENT && !it.inFlight
                } == true
            }

            is ExpiryProof.NotFound -> {
                requests.findForUpdate(proof.requestId)?.let { request ->
                    request.status != ProviderRequestStatus.SENT &&
                        request.claimedUntil.let { it == null || it < now } &&
                        markedInCurrentEnvironment(request.provider, request.claimedEnvironment)
                } == true
            }
        }

    override fun startPixCharge(request: PixChargeRequest): PixChargeView = pixCharges.start(request)

    override fun sendPixCharge(intentId: PaymentIntentId): PixChargeView = pixCharges.send(intentId)

    override fun pixCharge(intentId: PaymentIntentId): PixChargeView? = pixCharges.pixCharge(intentId)

    override fun pixCharges(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, PixChargeView> =
        pixCharges.pixCharges(intentIds)

    override fun requestRefund(
        intentId: PaymentIntentId,
        amount: Money,
    ): RefundView =
        // O estorno do cartão TEF (E25 do M7) não tem provedor: o `TefRefunds` o pede, sem cadência nem pedido.
        if (store.intent(intentId)?.provider == PaymentProviderCode.TEF) {
            tefRefunds.request(intentId, amount)
        } else {
            refundOrders.request(intentId, amount)
        }

    override fun sendRefund(refundId: UUID): RefundView {
        // O estorno TEF nada envia (o terminal reporta o resultado): só relê, sem lançar.
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da devolução não pode rodar dentro de uma transação."
        }
        return tefRefunds.find(refundId) ?: refundOrders.send(refundId)
    }

    override fun refund(refundId: UUID): RefundView? = tefRefunds.find(refundId) ?: refundOrders.refund(refundId)

    @Transactional(readOnly = true)
    override fun refunds(refundIds: Collection<UUID>): Map<UUID, RefundView> {
        val tef = tefRefunds.findAll(refundIds)
        return tef + refundOrders.refunds(refundIds - tef.keys)
    }

    override fun reportCardRefundResult(
        refundId: UUID,
        report: CardReport,
    ): CardReportOutcome = tefRefundReports.report(refundId, report)

    override fun refundSupport(intentId: PaymentIntentId): RefundSupport = refundOrders.support(intentId)

    override fun refundRefusalProven(refundId: UUID): Boolean = paymentRefunds.refusalProven(refundId)

    override fun startCardIntent(request: CardIntentRequest): CardIntentView = cardPayments.start(request)

    override fun sendTerminalOperation(intentId: PaymentIntentId): TerminalOperationView =
        terminalOperations.send(intentId)

    override fun terminalOperation(intentId: PaymentIntentId): TerminalOperationView? =
        terminalOperations.terminalOperation(intentId)

    override fun terminalOperations(
        intentIds: Collection<PaymentIntentId>,
    ): Map<PaymentIntentId, TerminalOperationView> = terminalOperations.operationsOf(intentIds)

    override fun cardTerminals(): List<CardTerminalView> = terminalOperations.cardTerminals()

    override fun reportCardResult(
        intentId: PaymentIntentId,
        report: CardReport,
    ): CardReportOutcome = cardPayments.report(intentId, report)

    override fun cardTransactions(intentId: PaymentIntentId): List<CardTransactionView> =
        cardPayments.transactions(intentId)

    override fun cardTransactions(
        intentIds: Collection<PaymentIntentId>,
    ): Map<PaymentIntentId, List<CardTransactionView>> = cardPayments.transactions(intentIds)

    override fun startCardAuthorization(request: CardAuthorizationRequest): CardAuthorizationView =
        cardAuthorizations.start(request)

    override fun sendCardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView =
        terminalAuthorizations.send(authorizationId)

    override fun cardAuthorizationTerminal(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView? =
        terminalAuthorizations.terminal(authorizationId)

    override fun reportCardAuthorizationResult(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome = cardAuthorizations.report(authorizationId, report)

    override fun cardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationView? =
        cardAuthorizations.authorization(authorizationId)

    override fun cardAuthorizationsToReview(
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<CardAuthorizationView> = cardAuthorizations.toReview(from, to, limit)

    override fun startCardCapture(
        authorizationId: CardAuthorizationId,
        amount: Money,
        purpose: PaymentPurpose,
    ): CardIntentView = cardAuthorizations.startCapture(authorizationId, amount, purpose)

    override fun sendCardCapture(intentId: PaymentIntentId): CardIntentView {
        terminalAuthorizations.sendCapture(intentId)
        return checkNotNull(cardAuthorizations.captureIntent(intentId)) { "Intenção de captura $intentId não relida" }
    }

    override fun releaseCardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView =
        cardAuthorizations.requestRelease(authorizationId)

    override fun sendCardAuthorizationRelease(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView =
        terminalAuthorizations.sendRelease(authorizationId)

    override fun reportCardAuthorizationRelease(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome = cardAuthorizations.release(authorizationId, report)

    /** As pré-autorizações TEF `PENDING` de janela do reporte passada (a seleção do job `payments-tef-expiry`). */
    fun overdueCardAuthorizations(
        now: Instant,
        limit: Int,
    ): List<CardAuthorizationId> = cardAuthorizations.overdue(now, limit)

    /** Vence a pré-autorização TEF sem reporte, sob a trava dela; devolve se venceu (E19 do M7). */
    fun expireCardAuthorization(id: CardAuthorizationId): Boolean = cardAuthorizations.expire(id)

    /** As devoluções de estorno TEF `REQUESTED` de prazo do reporte passado (a seleção do job do TEF). */
    fun overdueTefRefunds(
        now: Instant,
        limit: Int,
    ): List<UUID> = tefRefunds.overdue(now, limit)

    /** Vence o estorno TEF sem reporte, sob a trava da intenção e da devolução; devolve se venceu (E25 do M7). */
    fun expireTefRefund(refundId: UUID): Boolean = tefRefunds.expire(refundId)

    override fun registerCardToken(token: NewCardToken): CardTokenView = tokens.register(token)

    override fun cardTokens(owner: CardTokenOwner): List<CardTokenView> = tokens.ofOwner(owner)

    override fun removeCardToken(
        owner: CardTokenOwner,
        id: CardTokenId,
    ): CardTokenView = tokens.remove(owner, id)

    override fun scheduleCardTokenPurge(
        owner: CardTokenOwner,
        endedAt: Instant,
    ): Int = tokens.schedulePurge(owner, endedAt)

    override fun cancelCardTokenPurge(owner: CardTokenOwner): Int = tokens.cancelPurge(owner)

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}

internal fun PaymentIntent.summary(refundedAmount: Money) =
    PaymentIntentSummary(
        id,
        purpose,
        target,
        amount,
        provider,
        status,
        providerReference,
        createdAt,
        succeededAt,
        expiresAt,
        refundedAmount,
    )

internal fun PaymentIntent.succeeded() =
    PaymentSucceeded(
        id.value,
        purpose.value,
        target.type,
        target.id,
        amount,
        provider.value,
        providerReference,
        checkNotNull(succeededAt),
    )

internal fun PaymentIntent.failed() =
    PaymentFailed(id.value, purpose.value, target.type, target.id, checkNotNull(failureCode))

/**
 * Retrato da trilha de uma intenção: ids, valor, provedor e situação (a referência, só se existe; a pré-autorização,
 * só na captura).
 */
internal fun PaymentIntent.auditState(): Map<String, Any?> =
    mapOf(
        "purpose" to purpose.value,
        "targetType" to target.type,
        "targetId" to target.id.toString(),
        "amount" to amount.amount.toPlainString(),
        "provider" to provider.value,
        "status" to status.name,
        "hasProviderReference" to (providerReference != null),
    ) + cardAuthorizationId?.let { mapOf("cardAuthorizationId" to it.value.toString()) }.orEmpty()
