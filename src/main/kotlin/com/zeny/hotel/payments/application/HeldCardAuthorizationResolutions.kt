package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestOperation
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
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O que se decidiu de uma pré-autorização segura (E30 do M7): o que a order mostra, ou nada retido. */
enum class HeldCardAuthorizationAction { CONFIRMED, CLOSED }

/** Uma pré-autorização Smart POS segura (a linha da lista): o motivo, a situação gravada e o que está pedido nela. */
@Suppress("LongParameterList") // as colunas da linha
data class HeldCardAuthorizationView(
    val authorizationId: UUID,
    val provider: PaymentProviderCode,
    val holdReason: TerminalHoldReason,
    val status: CardAuthorizationStatus,
    val amount: Money,
    val createdAt: Instant,
    val captureInProgress: Boolean,
    val releaseRequested: Boolean,
)

/** A decisão gravada sobre uma pré-autorização segura, com a situação antes e depois dela (E30 do M7). */
@Suppress("LongParameterList") // as colunas da resolução
data class HeldCardAuthorizationResolutionView(
    val id: UUID,
    val authorizationId: UUID,
    val action: HeldCardAuthorizationAction,
    val holdReason: TerminalHoldReason,
    val statusBefore: CardAuthorizationStatus,
    val statusAfter: CardAuthorizationStatus,
    val captureIntentId: UUID?,
    val reconciliationRunId: UUID,
    val reconciliationItemId: UUID?,
    val reason: String,
    val resolvedBy: UUID,
    val approvedBy: UUID?,
    val resolvedAt: Instant,
)

/** A persistência da resolução das pré-autorizações seguras (E30 do M7), na transação corrente. */
interface HeldCardAuthorizationResolutionStore {
    /** Grava a resolução (só `INSERT`). */
    fun add(resolution: HeldCardAuthorizationResolutionView)

    /** As pré-autorizações Smart POS seguras, da mais nova à mais antiga, por cursor. */
    fun pending(
        after: UUID?,
        limit: Int,
    ): List<HeldCardAuthorizationView>

    /** Tira a marca de segura [reason] da pré-autorização [authorizationId]; `false` se ela não estava assim. */
    fun clearHold(
        authorizationId: CardAuthorizationId,
        reason: TerminalHoldReason,
    ): Boolean
}

/**
 * A pré-autorização segura que a consulta ao adquirente precisa: o provedor do pedido de início, a nossa referência (a
 * `external_reference` da order), o pedido (a correlação), o terminal e a order gravada (`null` quando nunca foi
 * gravada: `ORDER_NOT_RECORDED`, que se busca pela referência).
 */
data class HeldCardAuthorizationTarget(
    val provider: PaymentProviderCode,
    val reference: String,
    val requestId: UUID,
    val terminalRef: String,
    val orderId: String?,
)

/**
 * A resolução das pré-autorizações Smart POS seguras (E30 do M7), o mecanismo da E29 aplicado à
 * `payments.terminal_authorization`: a lista, o encerramento (nada ficou retido) e a confirmação (o que a order
 * mostra), com a prova da conciliação (execução da porta do provedor da pré-autorização que cobre a vida dela) e a
 * consulta nova ao adquirente, que o [HeldCardAuthorizationActions] faz fora da transação. Exige
 * `payments.reconciliation.manage` e, para resolver, a permissão sensível `payments.heldIntents.resolve` ou a
 * aprovação de um superior.
 *
 * A escrita trava a intenção de captura pendente (se houver) e depois a pré-autorização (a ordem do módulo), relê tudo,
 * aplica a transição do domínio, tira a marca de segura e grava a resolução *append-only*. As recusas de regra vêm
 * antes do consumo do token.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da resolução e os passos de cada recusa
class HeldCardAuthorizationResolutions(
    private val authorizations: CardAuthorizationStore,
    private val terminals: TerminalAuthorizationStore,
    private val resolutions: HeldCardAuthorizationResolutionStore,
    private val intents: PaymentIntentStore,
    private val requests: PaymentProviderRequestStore,
    private val reconciliation: ReconciliationStore,
    private val authorization: Authorization,
    private val actor: CurrentActor,
    private val audit: AuditContext,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    private val properties: PaymentsProperties,
    private val cards: CardPayments,
) {
    /** As pré-autorizações Smart POS seguras, da mais nova à mais antiga, por cursor. */
    fun list(page: PageParams): CursorPage<HeldCardAuthorizationView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        return CursorPage.fromRows(resolutions.pending(after, page.limit + 1), page.limit) {
            PageCursor.of(it.authorizationId.toString())
        }
    }

    /**
     * A primeira fase do encerramento, antes da consulta: as recusas de regra (sem trava e sem consumir o token) e a
     * order a consultar.
     */
    @Transactional(readOnly = true)
    fun closureTarget(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
    ): HeldCardAuthorizationTarget {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CLOSE_HELD_CARD_AUTHORIZATION, authorizationId)
        requireApprovalPath(action, approvalToken)
        validReason(reason)
        val held = held(authorizationId, lock = false)
        nothingCapturedProof(held, runId)
        return held.target
    }

    /**
     * Encerra a pré-autorização segura [authorizationId] com a prova da execução [runId] e as orders [consulted]: toda
     * order achada cancelada ou recusada sem pagamento, ou nenhuma. A `PENDING` vira `DECLINED` (`EXPIRED` sem order);
     * a `AUTHORIZED` vira `RELEASED`, com a intenção de captura pendente falha (`PaymentFailed`); a `EXPIRED` não muda.
     */
    @Audited(PaymentsAudit.CLOSE_HELD_CARD_AUTHORIZATION)
    @Transactional
    fun close(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
        consulted: ConsultedOrders?,
    ): HeldCardAuthorizationResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CLOSE_HELD_CARD_AUTHORIZATION, authorizationId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val held = held(authorizationId, lock = true)
        nothingCapturedProof(held, runId)
        requireOrdersFinal(held.target, consulted)
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = now()
        val card = held.authorization
        val before = card.status
        audit.track(PaymentsAudit.CARD_AUTHORIZATION, card.id.value) { card.auditState() }
        when (before) {
            CardAuthorizationStatus.PENDING -> {
                if (consulted?.orders.isNullOrEmpty()) card.expire(now) else card.decline(now)
            }

            CardAuthorizationStatus.AUTHORIZED -> {
                held.capture?.let { fail(it, now) }
                card.release(now)
            }

            else -> {
                Unit
            }
        }
        if (card.status != before) authorizations.update(card)
        return record(held, HeldCardAuthorizationAction.CLOSED, before, card.status, runId, null, text, outcome, now)
    }

    /**
     * A primeira fase da confirmação, antes da consulta: as recusas de regra (sem trava e sem consumir o token), a
     * prova da execução [runId] (e do item [itemId], se veio) e a order a consultar.
     */
    @Transactional(readOnly = true)
    fun confirmationTarget(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        itemId: UUID?,
        reason: String,
        approvalToken: String?,
    ): HeldCardAuthorizationTarget {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CONFIRM_HELD_CARD_AUTHORIZATION, authorizationId)
        requireApprovalPath(action, approvalToken)
        validReason(reason)
        val held = held(authorizationId, lock = false)
        confirmationProof(held, runId, itemId)
        return held.target
    }

    /**
     * Confirma a pré-autorização segura [authorizationId] pelo que a order [consulted] mostra, com a prova da execução
     * [runId]: a order autorizada que casa, sem transação da nossa referência na execução, deixa a pendente
     * `AUTHORIZED` e a autorizada como está (a captura pendente, que não aconteceu, falha e uma nova é aceita); a order
     * capturada pela nossa captura pendente, com o item [itemId] que a prova, grava a captura (`CAPTURED`, sobra
     * liberada, `PaymentSucceeded` do capturado). Senão `422`, sem gravar.
     */
    @Audited(PaymentsAudit.CONFIRM_HELD_CARD_AUTHORIZATION)
    @Transactional
    @Suppress("LongParameterList") // a prova, o motivo, a aprovação e a consulta
    fun confirm(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        itemId: UUID?,
        reason: String,
        approvalToken: String?,
        consulted: ConsultedOrders?,
    ): HeldCardAuthorizationResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CONFIRM_HELD_CARD_AUTHORIZATION, authorizationId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val held = held(authorizationId, lock = true)
        val item = confirmationProof(held, runId, itemId)
        val shown = shownBy(held, item, consulted)
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = now()
        val card = held.authorization
        val before = card.status
        val after =
            when (shown) {
                is Shown.Authorized -> {
                    audit.track(PaymentsAudit.CARD_AUTHORIZATION, card.id.value) { card.auditState() }
                    held.capture?.let { fail(it, now) }
                    if (before == CardAuthorizationStatus.PENDING) authorize(card, shown.payment, now)
                    card.status
                }

                is Shown.Captured -> {
                    cards.recordHeldCapture(checkNotNull(held.capture), terminalAliasOf(card), shown.payment)
                    CardAuthorizationStatus.CAPTURED
                }
            }
        return record(held, HeldCardAuthorizationAction.CONFIRMED, before, after, runId, item?.id, text, outcome, now)
    }

    /** O que a order consultada mostra e a confirmação aceita. */
    private sealed interface Shown {
        /** A order autorizada da pré-autorização: o valor segue reservado e nada foi capturado. */
        data class Authorized(
            val payment: TerminalPayment,
        ) : Shown

        /** A order capturada pela nossa captura pendente, provada pelo item da conciliação. */
        data class Captured(
            val payment: TerminalPayment,
        ) : Shown
    }

    /**
     * A prova da confirmação: com o item [itemId], ele existe (senão `400`), é da execução [runId] e é uma transação de
     * cartão da nossa referência (a captura, conferida contra a order em [shownBy]); sem item, a execução não traz
     * transação de cartão da nossa referência (nada capturado).
     */
    @Suppress("ThrowsCount") // cada prova que falta tem o seu código
    private fun confirmationProof(
        held: Held,
        runId: UUID,
        itemId: UUID?,
    ): ReconciliationItemView? {
        if (itemId == null) {
            nothingCapturedProof(held, runId)
            return null
        }
        val run = reconciliation.run(runId) ?: throw unknownRun()
        requireProofRun(run, held)
        val item = reconciliation.item(itemId) ?: throw unknownItem()
        val sameRun = reconciliation.runOfItem(itemId)?.id == run.id
        val ours =
            item.transactionKind == ProviderTransactionKind.CARD &&
                item.providerOurReference == held.target.reference
        if (!sameRun || !ours) throw proofMismatch()
        return item
    }

    /**
     * O que a order consultada mostra, conferido contra a pré-autorização e a prova: exatamente a order gravada, da
     * nossa referência, do nosso terminal, do valor pré-autorizado e de captura manual. Autorizada (sem item): a
     * pendente ou a autorizada sem liberação pedida. Capturada (com item): a nossa captura pendente, o pagamento da
     * pré-autorização no valor dela e o item com o mesmo pagamento e valor. A order ainda não autorizada, ou a
     * autorizada com a liberação pedida ou a pré-autorização vencida, é `422 HELD_INTENT_ORDER_NOT_FINAL` (o operador
     * cancela no terminal e encerra); qualquer outra, `422 HELD_INTENT_PROOF_MISMATCH`.
     */
    @Suppress("CyclomaticComplexMethod", "ThrowsCount") // cada caso da order tem a sua recusa
    private fun shownBy(
        held: Held,
        item: ReconciliationItemView?,
        consulted: ConsultedOrders?,
    ): Shown {
        val card = held.authorization
        val target = held.target
        // Sem a order gravada (`ORDER_NOT_RECORDED`) nada a captura nem a libera depois: só o encerramento resolve.
        if (target.orderId == null) throw proofMismatch()
        val order = consulted?.orders?.singleOrNull() ?: throw proofMismatch()
        val same =
            order.orderId == target.orderId &&
                order.externalReference == target.reference &&
                order.terminalRef == target.terminalRef &&
                order.amount == card.amount &&
                order.capture == TerminalCaptureMode.MANUAL
        if (!same) throw proofMismatch()
        val payment = order.payment
        return when (order.state) {
            TerminalOperationState.PENDING -> {
                throw orderNotFinal()
            }

            TerminalOperationState.AUTHORIZED -> {
                val ours =
                    payment != null &&
                        (card.providerPaymentId == null || payment.paymentId == card.providerPaymentId)
                if (item != null || !ours) throw proofMismatch()
                if (card.status == CardAuthorizationStatus.EXPIRED || held.releaseRequested) throw orderNotFinal()
                Shown.Authorized(checkNotNull(payment))
            }

            TerminalOperationState.APPROVED -> {
                val capture = held.capture
                val ours =
                    card.status == CardAuthorizationStatus.AUTHORIZED &&
                        capture != null &&
                        payment != null &&
                        payment.paymentId == card.providerPaymentId &&
                        payment.amount == capture.amount &&
                        item != null &&
                        item.providerReference == payment.paymentId &&
                        item.providerAmount == capture.amount
                if (!ours) throw proofMismatch()
                Shown.Captured(checkNotNull(payment))
            }

            else -> {
                throw proofMismatch()
            }
        }
    }

    /** A pendente aprovada pela order: `AUTHORIZED` com a validade da aprovação, como a verificação (D7 da E23). */
    private fun authorize(
        card: CardAuthorization,
        payment: TerminalPayment,
        now: Instant,
    ) {
        val approvedAt =
            payment.approvedAt
                .truncatedTo(ChronoUnit.MICROS)
                .coerceIn(card.createdAt, maxOf(card.createdAt, now))
        card.authorizeByProvider(
            checkNotNull(terminals.find(card.id)) { "Pré-autorização Smart POS sem terminal" }.terminalAlias,
            payment.paymentId,
            payment.authorizationCode,
            payment.brand,
            payment.last4,
            approvedAt + properties.smartPos.preAuthorizationValidity,
            now,
        )
        authorizations.update(card)
    }

    private fun terminalAliasOf(card: CardAuthorization): String =
        checkNotNull(terminals.find(card.id)) { "Pré-autorização Smart POS sem terminal" }.terminalAlias

    /** A pré-autorização segura lida (travada com [lock]), com o motivo e a captura pendente. */
    private data class Held(
        val authorization: CardAuthorization,
        val holdReason: TerminalHoldReason,
        val capture: PaymentIntent?,
        val target: HeldCardAuthorizationTarget,
        val releaseRequested: Boolean,
    )

    /**
     * A pré-autorização Smart POS segura: `404` se não existe (ou é do TEF), `422` se não está segura. Com [lock], a
     * intenção de captura pendente é travada antes da pré-autorização (a ordem do módulo), e a pré-autorização relida.
     */
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    private fun held(
        authorizationId: CardAuthorizationId,
        lock: Boolean,
    ): Held {
        val pendingCapture =
            intents.latestCaptureOf(authorizationId)?.takeIf { it.status == PaymentIntentStatus.PENDING }
        val capture = if (lock) pendingCapture?.let { intents.intentForUpdate(it.id) } else pendingCapture
        val card =
            (if (lock) authorizations.findForUpdate(authorizationId) else authorizations.find(authorizationId))
                ?.takeIf { it.mode == CardMode.SMART_POS }
                ?: throw notFound()
        val terminal = terminals.find(authorizationId)
        val holdReason = terminal?.heldReason
        if (terminal == null || holdReason == null || card.status !in RESOLVABLE) {
            throw BusinessRuleException(
                PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_HELD,
                "A pré-autorização não está segura: não há o que resolver.",
            )
        }
        // Relida sob as travas: outra captura que nasceu entre a leitura e a trava é corrida.
        val locked = capture?.takeIf { it.status == PaymentIntentStatus.PENDING }
        val current = intents.latestCaptureOf(authorizationId)?.takeIf { it.status == PaymentIntentStatus.PENDING }
        if (lock && current?.id != locked?.id) {
            throw ConflictException(ErrorCodes.CONCURRENT_UPDATE, "A pré-autorização mudou; tente de novo.")
        }
        val start = checkNotNull(requests.find(terminal.requestId)) { "Pré-autorização Smart POS sem pedido de início" }
        val release =
            requests.findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION)
        val target =
            HeldCardAuthorizationTarget(
                start.provider,
                start.idempotencyReference,
                start.id,
                terminal.terminalRef,
                start.remoteRef?.takeIf { start.status == ProviderRequestStatus.SENT },
            )
        // O cancelamento do vencimento (E23) numa `EXPIRED` não é a liberação pedida.
        val releaseRequested = release != null && card.status == CardAuthorizationStatus.AUTHORIZED
        return Held(card, holdReason, if (lock) locked else current, target, releaseRequested)
    }

    /**
     * A prova da conciliação de que nada foi capturado: a execução existe (senão `400`), é da porta do provedor da
     * pré-autorização, cobre o início dela e a janela do pedido mais a margem, e não traz transação de cartão da nossa
     * referência (senão `422`).
     */
    private fun nothingCapturedProof(
        held: Held,
        runId: UUID,
    ): ReconciliationRunView {
        val run = reconciliation.run(runId) ?: throw unknownRun()
        requireProofRun(run, held)
        val ours =
            reconciliation.itemsByOurReference(runId, held.target.reference).filter {
                it.transactionKind == ProviderTransactionKind.CARD
            }
        if (ours.isNotEmpty()) throw proofMismatch()
        return run
    }

    /** A execução da porta do provedor da pré-autorização, que cobre a vida dela; senão `422`. */
    private fun requireProofRun(
        run: ReconciliationRunView,
        held: Held,
    ) {
        val card = held.authorization
        val margin = maxOf(properties.reconciliation.edgeTolerance, properties.smartPos.expiryGrace)
        val covers = run.windowStart <= card.createdAt && card.reportExpiresAt + margin < run.windowEnd
        if (run.source != ReconciliationSource.PROVIDER || run.provider != held.target.provider || !covers) {
            throw proofMismatch()
        }
    }

    /**
     * Toda order achada é da nossa referência e, se há a gravada, só ela, e está cancelada ou recusada sem pagamento; a
     * busca que não achou nenhuma também prova. Senão `422 HELD_INTENT_ORDER_NOT_FINAL`.
     */
    private fun requireOrdersFinal(
        target: HeldCardAuthorizationTarget,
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
        if (!final) throw orderNotFinal()
    }

    /** A intenção de captura pendente falha: a pré-autorização resolvida não a captura mais. */
    private fun fail(
        capture: PaymentIntent,
        now: Instant,
    ) {
        audit.track(PaymentsAudit.PAYMENT_INTENT, capture.id.value) { capture.auditState() }
        capture.markFailed(RESOLVED_CODE, now)
        intents.flush()
        events.publishEvent(capture.failed())
    }

    @Suppress("LongParameterList") // as colunas da resolução
    private fun record(
        held: Held,
        action: HeldCardAuthorizationAction,
        before: CardAuthorizationStatus,
        after: CardAuthorizationStatus,
        runId: UUID,
        itemId: UUID?,
        reason: String,
        outcome: SensitiveAuthorization,
        now: Instant,
    ): HeldCardAuthorizationResolutionView {
        if (!resolutions.clearHold(held.authorization.id, held.holdReason)) {
            throw ConflictException(ErrorCodes.CONCURRENT_UPDATE, "A pré-autorização mudou; tente de novo.")
        }
        val resolution =
            HeldCardAuthorizationResolutionView(
                UuidV7.generate(),
                held.authorization.id.value,
                action,
                held.holdReason,
                before,
                after,
                held.capture?.id?.value,
                runId,
                itemId,
                reason,
                actor.current().userId.value,
                (outcome as? SensitiveAuthorization.ByApproval)?.approverId?.value,
                now,
            )
        resolutions.add(resolution)
        // O motivo vai à trilha (sem número de cartão: o DTO o recusa); nunca a referência nem a order.
        audit.created(PaymentsAudit.HELD_CARD_AUTHORIZATION_RESOLUTION, resolution.id) {
            mapOf(
                "authorizationId" to resolution.authorizationId.toString(),
                "action" to resolution.action.name,
                "holdReason" to resolution.holdReason.name,
                "statusBefore" to resolution.statusBefore.name,
                "statusAfter" to resolution.statusAfter.name,
                "captureIntentId" to resolution.captureIntentId?.toString(),
                "reconciliationRunId" to resolution.reconciliationRunId.toString(),
                "reconciliationItemId" to resolution.reconciliationItemId?.toString(),
                "reason" to resolution.reason,
            )
        }
        return resolution
    }

    private fun sensitiveAction(
        action: String,
        authorizationId: CardAuthorizationId,
    ) = SensitiveAction(
        action,
        PaymentsPermissions.HELD_INTENTS_RESOLVE,
        "${PaymentsAudit.CARD_AUTHORIZATION}:${authorizationId.value}",
    )

    /** Sem a permissão sensível e sem token: `403 APPROVAL_REQUIRED`, antes de qualquer leitura de prova. */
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

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun notFound() =
        NotFoundException(PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_FOUND, "A pré-autorização não existe.")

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
            "A prova da conciliação não serve para esta pré-autorização; nada foi gravado.",
        )

    private fun orderNotFinal() =
        BusinessRuleException(
            PaymentsErrorCodes.HELD_INTENT_ORDER_NOT_FINAL,
            "O adquirente não mostra a order da pré-autorização como a resolução pede; nada foi gravado. Se ela " +
                "ainda segura valor, cancele-a no terminal e tente de novo.",
        )

    private companion object {
        /** O código da falha da intenção de captura pendente de uma pré-autorização resolvida. */
        const val RESOLVED_CODE = "HELD_CARD_AUTHORIZATION_RESOLVED"
        val RESOLVABLE =
            setOf(CardAuthorizationStatus.PENDING, CardAuthorizationStatus.AUTHORIZED, CardAuthorizationStatus.EXPIRED)
        val FINAL_WITHOUT_PAYMENT = setOf(TerminalOperationState.CANCELED, TerminalOperationState.DECLINED)
        const val MIN_REASON = 3
        const val MAX_REASON = 500
    }
}
