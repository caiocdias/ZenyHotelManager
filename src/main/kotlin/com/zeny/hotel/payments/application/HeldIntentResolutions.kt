package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardTransactionKind
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ApprovalRequiredException
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import com.zeny.hotel.shared.SensitiveAction
import com.zeny.hotel.shared.SensitiveAuthorization
import com.zeny.hotel.shared.UuidV7
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O que se decidiu de uma intenção de venda segura (D2 da E29 do M7). */
enum class HeldIntentAction { CONFIRMED, CLOSED }

/** A forma de pagar de uma intenção segura. A lista pode crescer. */
enum class HeldIntentMethod { PIX, SMART_POS }

/**
 * Por que a intenção de venda está segura (D1 da E29 do M7): no Pix, a divergência de confirmação; no Smart POS, o
 * motivo da operação de terminal.
 */
enum class HeldReason {
    AMOUNT_MISMATCH,
    DUPLICATE_END_TO_END_ID,
    MISMATCH,
    UNKNOWN_STATE,
    ORDER_NOT_RECORDED,
    ;

    /** Segura de uma venda Smart POS (a operação de terminal); as outras são do Pix. */
    val smartPos: Boolean get() = this == MISMATCH || this == UNKNOWN_STATE || this == ORDER_NOT_RECORDED

    companion object {
        fun of(kind: ConfirmationDiscrepancyKind): HeldReason? = entries.firstOrNull { it.name == kind.name }
    }
}

/** Uma intenção de venda segura, pendente e sem resolução (a linha da lista). */
data class HeldIntentView(
    val intentId: UUID,
    val provider: PaymentProviderCode,
    val method: HeldIntentMethod,
    val holdReason: HeldReason,
    val amount: Money,
    val createdAt: Instant,
    val expiresAt: Instant?,
)

/** A decisão gravada sobre uma intenção segura, com a situação da intenção depois dela (D2 e D8 da E29 do M7). */
@Suppress("LongParameterList") // as colunas da resolução
data class HeldIntentResolutionView(
    val id: UUID,
    val intentId: UUID,
    val action: HeldIntentAction,
    val holdReason: HeldReason,
    val reconciliationRunId: UUID,
    val reconciliationItemId: UUID?,
    val reason: String,
    val resolvedBy: UUID,
    val approvedBy: UUID?,
    val resolvedAt: Instant,
    val status: PaymentIntentStatus,
)

/** A persistência da resolução das intenções seguras (D2 da E29 do M7), na transação corrente: só `INSERT`. */
interface HeldIntentResolutionStore {
    /** Grava a resolução; uma por intenção (o índice único, inclusive na corrida, lança `DuplicateKeyException`). */
    fun add(resolution: HeldIntentResolutionView)

    /** A resolução da intenção [intentId], com a situação dela agora; `null` se nunca foi resolvida. */
    fun of(intentId: UUID): HeldIntentResolutionView?

    /** As intenções seguras de venda, `PENDING` e sem resolução, da mais nova à mais antiga, por cursor. */
    fun pending(
        after: UUID?,
        limit: Int,
    ): List<HeldIntentView>

    /** O motivo pelo qual a intenção Pix está segura (a divergência mais antiga que segura), ou `null`. */
    fun pixHoldReason(intentId: UUID): HeldReason?

    /** O motivo pelo qual a operação de terminal da intenção está segura (`held_reason`), ou `null`. */
    fun smartPosHoldReason(intentId: UUID): HeldReason?

    /** Os `endToEndId` que as divergências do [kind] da intenção observaram (o dinheiro que chegou, D5). */
    fun observedEndToEndIds(
        intentId: UUID,
        kind: ConfirmationDiscrepancyKind,
    ): List<String>
}

/**
 * A operação Smart POS da intenção segura, o que a consulta ao adquirente precisa (D10 da E29 do M7): a nossa
 * [reference] (a `external_reference` da order), o pedido ([requestId], a correlação), o terminal e o [orderId] gravado
 * (`null` quando a order nunca foi gravada: `ORDER_NOT_RECORDED`, que se busca pela referência).
 */
data class SmartPosTarget(
    val provider: PaymentProviderCode,
    val reference: String,
    val requestId: UUID,
    val terminalRef: String,
    val terminalAlias: String,
    val orderId: String?,
)

/** As orders que a consulta ao adquirente devolveu (D10); a resposta que não se entende nem chega a existir. */
data class ConsultedOrders(
    val orders: List<TerminalOperationStatus>,
)

/** O que a prova da confirmação mostra: no Pix o `endToEndId`; no Smart POS o pagamento aprovado da consulta. */
private sealed interface Proven {
    data class Pix(
        val endToEndId: String,
    ) : Proven

    data class Card(
        val terminalAlias: String,
        val payment: TerminalPayment,
    ) : Proven
}

/**
 * O predicado único da prova (D4 da E29 do M7), usado pela confirmação (o item prova a intenção) e pelo encerramento
 * (nenhum item a prova): o item traz a nossa [reference] da intenção (no Pix, o `txid`; no Smart POS, a
 * `external_reference`), o valor da intenção e uma `providerReference` que [paidAnother] diz não pagar outra
 * intenção, de transação do tipo [kind] (`PIX` no Pix, `CARD` no Smart POS).
 */
internal fun paysIntent(
    item: ReconciliationItemView,
    intent: PaymentIntent,
    reference: String,
    kind: ProviderTransactionKind,
    paidAnother: (providerReference: String) -> Boolean,
): Boolean =
    item.transactionKind == kind &&
        item.providerOurReference == reference &&
        item.providerAmount == intent.amount &&
        item.providerReference?.let { !paidAnother(it) } == true

/**
 * A resolução das intenções de venda seguras (E29 do M7): a lista, a confirmação e o encerramento (o Smart POS com a
 * consulta ao adquirente da D10, que o [HeldIntentActions] faz fora da transação), tudo no `payments` (a §3.1
 * proíbe `payments → billing`); o `billing` reage ao
 * `PaymentFailed` e à leitura da situação da intenção. Exige `payments.reconciliation.manage` e, para resolver, a
 * permissão sensível `payments.heldIntents.resolve` ou a aprovação de um superior (D7).
 *
 * O encerramento só vale com a prova (D5): a execução da conciliação do provedor da intenção, pela porta (nunca o
 * extrato), cuja janela estrita cobre a vida da intenção, sem item que a pague. A transação com a nossa referência e
 * outro valor, que não paga outra intenção, carrega dinheiro sem dono: não impede o encerramento, e o item dela fica na
 * resolução (D3). A intenção é lida `FOR UPDATE` e só a primeira resolução vence.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da resolução e os passos de cada recusa
class HeldIntentResolutions(
    private val intents: PaymentIntentStore,
    private val resolutions: HeldIntentResolutionStore,
    private val reconciliation: ReconciliationStore,
    private val authorization: Authorization,
    private val actor: CurrentActor,
    private val audit: AuditContext,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    private val properties: PaymentsProperties,
    private val operations: TerminalOperationStore,
    private val requests: PaymentProviderRequestStore,
    private val cardTransactions: CardTransactionStore,
    private val cards: CardPayments,
    private val settlements: HeldIntentSettlementStore,
) {
    /** As intenções seguras de venda pendentes e sem resolução, da mais nova à mais antiga, por cursor. */
    fun list(page: PageParams): CursorPage<HeldIntentView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        return CursorPage.fromRows(resolutions.pending(after, page.limit + 1), page.limit) {
            PageCursor.of(it.intentId.toString())
        }
    }

    /**
     * Confirma a intenção segura [intentId] com o item [itemId] da conciliação (D4, D6 e D7): `SUCCEEDED` com o valor
     * da intenção, o instante do provedor limitado a `[criação, agora]` e, no Pix, o `endToEndId` do item;
     * `PaymentSucceeded` pelo outbox (o `billing` registra no turno ou "a alocar"). A regra de divergência da
     * confirmação automática não passa por aqui: a prova é o item. As recusas de regra vêm antes do consumo do token.
     */
    @Audited(PaymentsAudit.CONFIRM_HELD_INTENT)
    @Transactional
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    fun confirm(
        intentId: PaymentIntentId,
        itemId: UUID,
        reason: String,
        approvalToken: String?,
        consulted: ConsultedOrders? = null,
    ): HeldIntentResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CONFIRM_HELD_INTENT, intentId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId)
        val item = reconciliation.item(itemId) ?: throw unknownItem()
        val run = providerRunOfItem(itemId, intent)
        val proven = provenPayment(intent, item, holdReason, consulted)
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        try {
            when (proven) {
                // A venda e a confirmação pelo mesmo caminho do aprovado da verificação (o evento sai dele).
                is Proven.Card -> cards.recordHeldApproval(intent, proven.terminalAlias, proven.payment)

                is Proven.Pix -> confirmPix(intent, item, proven.endToEndId, now)
            }
        } catch (e: DuplicateKeyException) {
            // A corrida no índice de `card_transaction (provider_payment_id, kind)` (D6): conflito.
            throw alreadyResolved().also { it.addSuppressed(e) }
        } catch (e: DataIntegrityViolationException) {
            // A corrida no índice do `endToEndId` com outra intenção (D6): conflito; qualquer outra violação é erro.
            if (e.mostSpecificCause.message?.contains(END_TO_END_INDEX) != true) throw e
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        return record(
            HeldIntentResolutionView(
                UuidV7.generate(),
                intentId.value,
                HeldIntentAction.CONFIRMED,
                holdReason,
                run.id,
                item.id,
                text,
                actor.current().userId.value,
                (outcome as? SensitiveAuthorization.ByApproval)?.approverId?.value,
                now,
                intent.status,
            ),
        )
    }

    /**
     * Encerra a intenção segura [intentId] com a prova da execução [runId] (D5 e D6): `FAILED` com
     * `HELD_INTENT_CLOSED` e `PaymentFailed` pelo outbox. As recusas de regra vêm antes do consumo do token.
     */
    @Audited(PaymentsAudit.CLOSE_HELD_INTENT)
    @Transactional
    fun close(
        intentId: PaymentIntentId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
        consulted: ConsultedOrders? = null,
    ): HeldIntentResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CLOSE_HELD_INTENT, intentId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId)
        val money = closureProof(intent, holdReason, runId)
        val returnedOutside =
            holdReason == HeldReason.MISMATCH && refundedOtherValue(smartPosTarget(intent), intent, consulted)
        if (holdReason.smartPos && !returnedOutside) requireOrdersFinal(smartPosTarget(intent), consulted)
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intent.markFailed(CLOSED_CODE, now)
        intents.flush()
        events.publishEvent(intent.failed())
        val resolution =
            record(
                HeldIntentResolutionView(
                    UuidV7.generate(),
                    intentId.value,
                    HeldIntentAction.CLOSED,
                    holdReason,
                    runId,
                    money,
                    text,
                    actor.current().userId.value,
                    (outcome as? SensitiveAuthorization.ByApproval)?.approverId?.value,
                    now,
                    intent.status,
                ),
            )
        if (returnedOutside) recordReturnedOutside(resolution)
        return resolution
    }

    /**
     * O dinheiro de outro valor que o adquirente mostra devolvido no terminal (E41 do M7): a resolução da intenção
     * segura já final da E40 (`RETURNED_OUTSIDE`), na mesma transação e com a mesma aprovação do encerramento, tira o
     * `held` e registra o caminho do dinheiro; o item da conciliação, se a execução o mostrou, é o mesmo.
     */
    private fun recordReturnedOutside(resolution: HeldIntentResolutionView) {
        val settlement =
            HeldIntentSettlementView(
                UuidV7.generate(),
                resolution.intentId,
                HeldIntentSettlementOutcome.RETURNED_OUTSIDE,
                resolution.holdReason,
                resolution.status,
                resolution.reconciliationItemId,
                resolution.reason,
                resolution.resolvedBy,
                resolution.approvedBy,
                resolution.resolvedAt,
            )
        try {
            settlements.add(settlement)
        } catch (e: DuplicateKeyException) {
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        audit.created(PaymentsAudit.HELD_INTENT_SETTLEMENT, settlement.id) {
            mapOf(
                "intentId" to settlement.intentId.toString(),
                "outcome" to settlement.outcome.name,
                "holdReason" to settlement.holdReason.name,
                "intentStatus" to settlement.intentStatus.name,
                "reconciliationItemId" to settlement.reconciliationItemId?.toString(),
                "reason" to settlement.reason,
            )
        }
    }

    /**
     * A order da `MISMATCH` com pagamento aprovado de **outro valor** já devolvido por inteiro no terminal (E41 do M7):
     * exatamente uma order (a gravada, ou a única achada pela referência) da nossa referência, do nosso terminal e de
     * venda automática, `REFUNDED`, com o pagamento de valor diferente do da intenção, que não está noutra venda, e o
     * reembolso `REFUNDED` do valor inteiro do pagamento. O reembolso parcial ou em processamento não serve: o operador
     * espera e repete.
     */
    private fun refundedOtherValue(
        target: SmartPosTarget,
        intent: PaymentIntent,
        consulted: ConsultedOrders?,
    ): Boolean {
        val order = consulted?.orders?.singleOrNull()
        val payment = order?.payment
        val refund = order?.refund
        return order != null &&
            payment != null &&
            refund != null &&
            order.state == TerminalOperationState.REFUNDED &&
            order.externalReference == target.reference &&
            order.terminalRef == target.terminalRef &&
            (target.orderId == null || order.orderId == target.orderId) &&
            order.capture == TerminalCaptureMode.AUTOMATIC &&
            payment.amount != intent.amount &&
            refund.state == ProviderRefundState.REFUNDED &&
            refund.amount == payment.amount &&
            cardTransactions.findByProviderPayment(payment.paymentId, CardTransactionKind.SALE) == null
    }

    /**
     * A primeira fase da confirmação Smart POS, antes da consulta ao adquirente (D10): as mesmas recusas de regra da
     * escrita, sem trava e sem consumir o token, e a operação a consultar; `null` se a intenção não é Smart POS (o Pix
     * não consulta nada). Fica fora da transação de escrita, que a consulta nunca segura.
     */
    @Transactional(readOnly = true)
    fun confirmationTarget(
        intentId: PaymentIntentId,
        itemId: UUID,
        reason: String,
        approvalToken: String?,
    ): SmartPosTarget? {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        requireApprovalPath(sensitiveAction(PaymentsAudit.CONFIRM_HELD_INTENT, intentId), approvalToken)
        validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId, lock = false)
        if (!holdReason.smartPos) return null
        val item = reconciliation.item(itemId) ?: throw unknownItem()
        providerRunOfItem(itemId, intent)
        val reference = checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" }
        if (!paysIntent(
                item,
                intent,
                reference,
                kindOf(holdReason),
                paidAnotherOf(intent, holdReason),
            )
        ) {
            throw proofMismatch()
        }
        return smartPosTarget(intent)
    }

    /** A primeira fase do encerramento Smart POS, como [confirmationTarget]: as recusas da D5 e a operação. */
    @Transactional(readOnly = true)
    fun closureTarget(
        intentId: PaymentIntentId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
    ): SmartPosTarget? {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        requireApprovalPath(sensitiveAction(PaymentsAudit.CLOSE_HELD_INTENT, intentId), approvalToken)
        validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId, lock = false)
        if (!holdReason.smartPos) return null
        closureProof(intent, holdReason, runId)
        return smartPosTarget(intent)
    }

    /**
     * A prova do encerramento (D5): a execução cobre a vida da intenção e nenhum item a paga. Devolve o item da
     * transação que carrega dinheiro sem dono, se houver.
     */
    @Suppress("ThrowsCount") // cada recusa da prova tem o seu código
    private fun closureProof(
        intent: PaymentIntent,
        holdReason: HeldReason,
        runId: UUID,
    ): UUID? {
        val reference = checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" }
        val run = reconciliation.run(runId) ?: throw unknownRun()
        requireProofRun(run, intent, holdReason)
        val items = reconciliation.itemsByOurReference(runId, reference)
        val paidAnother = paidAnotherOf(intent, holdReason)
        val kind = kindOf(holdReason)
        if (items.any { paysIntent(it, intent, reference, kind, paidAnother) }) throw proofMismatch()
        // O dinheiro sem dono: a transação da nossa referência com outro valor, que não paga outra intenção (D5).
        val money =
            items.filter {
                it.transactionKind == kind &&
                    it.providerOurReference == reference &&
                    it.providerReference?.let { providerReference -> !paidAnother(providerReference) } == true
            }
        if (holdReason != HeldReason.AMOUNT_MISMATCH) return money.firstOrNull()?.id
        // A listagem do provedor tem de trazer a transação de cada `endToEndId` que a divergência observou (I1): sem
        // ela, a lista está incompleta e o dinheiro sem dono não seria visto.
        val observed = resolutions.observedEndToEndIds(intent.id.value, ConfirmationDiscrepancyKind.AMOUNT_MISMATCH)
        val proofs = observed.map { e2e -> money.firstOrNull { it.providerReference == e2e } ?: throw proofMismatch() }
        return proofs.firstOrNull()?.id ?: money.firstOrNull()?.id
    }

    private fun kindOf(holdReason: HeldReason) =
        if (holdReason.smartPos) ProviderTransactionKind.CARD else ProviderTransactionKind.PIX

    private fun confirmPix(
        intent: PaymentIntent,
        item: ReconciliationItemView,
        endToEndId: String,
        now: Instant,
    ) {
        val occurredAt = (item.providerOccurredAt ?: now).truncatedTo(ChronoUnit.MICROS)
        intent.markSucceeded(
            intent.providerReference,
            occurredAt.coerceIn(intent.createdAt, maxOf(intent.createdAt, now)),
            endToEndId,
        )
        intents.flush()
        events.publishEvent(intent.succeeded())
    }

    /** A operação da intenção Smart POS: o terminal e a order gravada (o pedido `SENT` com a order). */
    private fun smartPosTarget(intent: PaymentIntent): SmartPosTarget {
        val operation =
            checkNotNull(operations.find(intent.id)) { "Intenção segura Smart POS sem operação de terminal" }
        val request = requests.find(operation.requestId)
        val orderId = request?.takeIf { it.status == ProviderRequestStatus.SENT }?.remoteRef
        return SmartPosTarget(
            intent.provider,
            checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" },
            operation.requestId,
            operation.terminalRef,
            operation.terminalAlias,
            orderId,
        )
    }

    /**
     * O pagamento aprovado da consulta (D10): exatamente uma order (a gravada, ou a única achada pela referência) que
     * casa (a nossa referência, o terminal, o valor da intenção e a venda automática) e aprovada com o pagamento cujo
     * id é o do item da conciliação; senão `null`.
     */
    private fun approvedPaymentOf(
        target: SmartPosTarget,
        intent: PaymentIntent,
        item: ReconciliationItemView,
        consulted: ConsultedOrders?,
    ): TerminalPayment? {
        val order = consulted?.orders?.singleOrNull() ?: return null
        val payment = order.payment
        val matches =
            order.state == TerminalOperationState.APPROVED &&
                order.externalReference == target.reference &&
                order.terminalRef == target.terminalRef &&
                order.amount == intent.amount &&
                order.capture == TerminalCaptureMode.AUTOMATIC &&
                (target.orderId == null || order.orderId == target.orderId) &&
                payment != null &&
                payment.amount == intent.amount &&
                payment.paymentId == item.providerReference
        return if (matches) payment else null
    }

    /**
     * Toda order achada é final e sem pagamento (cancelada, expirada ou recusada), da nossa referência e, se há a
     * gravada, só ela (D10); a busca que não achou nenhuma também prova. Senão `422 HELD_INTENT_ORDER_NOT_FINAL`.
     */
    private fun requireOrdersFinal(
        target: SmartPosTarget,
        consulted: ConsultedOrders?,
    ) {
        val orders = consulted?.orders
        val final =
            orders != null &&
                (target.orderId == null || orders.size == 1) &&
                orders.all {
                    it.externalReference == target.reference &&
                        (target.orderId == null || it.orderId == target.orderId) &&
                        it.state in FINAL_WITHOUT_PAYMENT
                }
        if (!final) {
            throw BusinessRuleException(
                PaymentsErrorCodes.HELD_INTENT_ORDER_NOT_FINAL,
                "O adquirente não mostra toda order da intenção cancelada, expirada ou recusada; nada foi gravado.",
            )
        }
    }

    /** O motivo pelo qual a intenção está segura, por modo: a divergência do Pix ou o motivo da operação (D1). */
    internal fun heldReasonOf(intentId: PaymentIntentId): HeldReason? =
        resolutions.pixHoldReason(intentId.value) ?: resolutions.smartPosHoldReason(intentId.value)

    /**
     * A intenção travada (`FOR UPDATE`), segura e sem resolução: `404` se não existe, `409` se já resolvida (inclusive
     * pela corrida), `422` se não é uma venda segura pendente.
     */
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    private fun lockedHeld(
        intentId: PaymentIntentId,
        lock: Boolean = true,
    ): Pair<PaymentIntent, HeldReason> {
        val intent = (if (lock) intents.intentForUpdate(intentId) else intents.intent(intentId)) ?: throw notFound()
        if (resolutions.of(intentId.value) != null) throw alreadyResolved()
        val holdReason = heldReasonOf(intentId)
        if (intent.status != PaymentIntentStatus.PENDING || holdReason == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_INTENT_NOT_HELD,
                "A intenção não é uma venda segura pendente: não há o que resolver.",
            )
        }
        return intent to holdReason
    }

    /** A execução do item, pela porta do provedor da intenção (nunca o extrato); senão `422`. */
    private fun providerRunOfItem(
        itemId: UUID,
        intent: PaymentIntent,
    ): ReconciliationRunView {
        val run = reconciliation.runOfItem(itemId) ?: throw unknownItem()
        if (run.source != ReconciliationSource.PROVIDER || run.provider != intent.provider) throw proofMismatch()
        return run
    }

    /**
     * O item prova a intenção (D4)? No Pix, o `endToEndId` a gravar; no Smart POS, o pagamento aprovado da consulta ao
     * adquirente (D10), que dá os dados da venda; sem consulta que prove, `422`.
     */
    @Suppress("ThrowsCount") // cada prova que falta é a mesma recusa, em passos diferentes
    private fun provenPayment(
        intent: PaymentIntent,
        item: ReconciliationItemView,
        holdReason: HeldReason,
        consulted: ConsultedOrders?,
    ): Proven {
        val reference = checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" }
        if (!paysIntent(
                item,
                intent,
                reference,
                kindOf(holdReason),
                paidAnotherOf(intent, holdReason),
            )
        ) {
            throw proofMismatch()
        }
        if (holdReason.smartPos) {
            val target = smartPosTarget(intent)
            val payment = approvedPaymentOf(target, intent, item, consulted) ?: throw proofMismatch()
            return Proven.Card(target.terminalAlias, payment)
        }
        val endToEndId = item.providerReference
        if (endToEndId == null || !PaymentIdentifiers.isEndToEndId(endToEndId)) throw proofMismatch()
        return Proven.Pix(endToEndId)
    }

    /** A execução tem de ser da porta do provedor da intenção e cobrir a vida dela (D5); senão `422`. */
    private fun requireProofRun(
        run: ReconciliationRunView,
        intent: PaymentIntent,
        holdReason: HeldReason,
    ) {
        val expiresAt = intent.expiresAt
        val covers =
            expiresAt != null &&
                run.windowStart <= intent.createdAt &&
                expiresAt + marginOf(holdReason) < run.windowEnd
        if (run.source != ReconciliationSource.PROVIDER || run.provider != intent.provider || !covers) {
            throw proofMismatch()
        }
    }

    /** A margem depois da validade: a maior entre a tolerância de borda da conciliação e a do modo. */
    private fun marginOf(holdReason: HeldReason): Duration {
        val grace =
            when (holdReason) {
                HeldReason.AMOUNT_MISMATCH, HeldReason.DUPLICATE_END_TO_END_ID -> properties.pix.expiryGrace
                else -> properties.smartPos.expiryGrace
            }
        return maxOf(properties.reconciliation.edgeTolerance, grace)
    }

    /**
     * Pix: o `endToEndId` já é o de outra intenção confirmada; Smart POS: o id do pagamento já está numa venda de
     * `card_transaction` (D4).
     */
    private fun paidAnotherOf(
        intent: PaymentIntent,
        holdReason: HeldReason,
    ): (String) -> Boolean =
        if (holdReason.smartPos) {
            { paymentId -> cardTransactions.findByProviderPayment(paymentId, CardTransactionKind.SALE) != null }
        } else {
            { reference -> intents.endToEndIdUsedByAnother(reference, intent.id) }
        }

    private fun record(resolution: HeldIntentResolutionView): HeldIntentResolutionView {
        try {
            resolutions.add(resolution)
        } catch (e: DuplicateKeyException) {
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        // O motivo vai à trilha (sem número de cartão: o DTO o recusa); nunca a referência do provedor nem o e2e.
        audit.created(PaymentsAudit.HELD_INTENT_RESOLUTION, resolution.id) {
            mapOf(
                "intentId" to resolution.intentId.toString(),
                "action" to resolution.action.name,
                "holdReason" to resolution.holdReason.name,
                "reconciliationRunId" to resolution.reconciliationRunId.toString(),
                "reconciliationItemId" to resolution.reconciliationItemId?.toString(),
                "reason" to resolution.reason,
            )
        }
        return resolution
    }

    private fun sensitiveAction(
        action: String,
        intentId: PaymentIntentId,
    ) = SensitiveAction(action, PaymentsPermissions.HELD_INTENTS_RESOLVE, "payments.payment-intent:${intentId.value}")

    /** Sem a permissão sensível e sem token: `403 APPROVAL_REQUIRED`, antes de qualquer leitura de prova (D7). */
    private fun requireApprovalPath(
        action: SensitiveAction,
        approvalToken: String?,
    ) {
        if (approvalToken == null && authorization.grantOrNull(PaymentsPermissions.HELD_INTENTS_RESOLVE) == null) {
            throw ApprovalRequiredException(action)
        }
    }

    private fun validReason(reason: String): String {
        val text = reason.trim()
        if (text.length !in MIN_REASON..MAX_REASON) {
            val message = "O motivo vai de $MIN_REASON a $MAX_REASON caracteres."
            throw InvalidInputException(
                ErrorCodes.VALIDATION_FAILED,
                message,
                listOf(FieldViolation("reason", "SIZE", message)),
            )
        }
        return text
    }

    private fun notFound() =
        NotFoundException(PaymentsErrorCodes.PAYMENT_INTENT_NOT_FOUND, "A intenção de pagamento não existe.")

    private fun unknownRun(): InvalidInputException {
        val message = "A execução da conciliação não existe."
        return InvalidInputException(
            PaymentsErrorCodes.HELD_INTENT_UNKNOWN_RECONCILIATION_RUN,
            message,
            listOf(FieldViolation("reconciliationRunId", "UNKNOWN", message)),
        )
    }

    private fun unknownItem(): InvalidInputException {
        val message = "O item da conciliação não existe."
        return InvalidInputException(
            PaymentsErrorCodes.HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM,
            message,
            listOf(FieldViolation("reconciliationItemId", "UNKNOWN", message)),
        )
    }

    private fun proofMismatch() =
        BusinessRuleException(
            PaymentsErrorCodes.HELD_INTENT_PROOF_MISMATCH,
            "A prova da conciliação não serve para esta intenção; nada foi gravado.",
        )

    private fun alreadyResolved() =
        ConflictException(
            PaymentsErrorCodes.PAYMENT_INTENT_ALREADY_RESOLVED,
            "A intenção segura já foi confirmada ou encerrada.",
        )

    private companion object {
        const val CLOSED_CODE = "HELD_INTENT_CLOSED"
        const val END_TO_END_INDEX = "payment_intent_end_to_end_id_uk"
        val FINAL_WITHOUT_PAYMENT = setOf(TerminalOperationState.CANCELED, TerminalOperationState.DECLINED)
        const val MIN_REASON = 3
        const val MAX_REASON = 500
    }
}
