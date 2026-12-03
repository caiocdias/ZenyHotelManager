package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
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
}

/**
 * O predicado único da prova (D4 da E29 do M7), usado pela confirmação (o item prova a intenção) e pelo encerramento
 * (nenhum item a prova): o item traz a nossa [reference] da intenção (no Pix, o `txid`; no Smart POS, a
 * `external_reference`), o valor da intenção e uma `providerReference` que [paidAnother] diz não pagar outra intenção.
 */
internal fun paysIntent(
    item: ReconciliationItemView,
    intent: PaymentIntent,
    reference: String,
    paidAnother: (providerReference: String) -> Boolean,
): Boolean =
    item.providerOurReference == reference &&
        item.providerAmount == intent.amount &&
        item.providerReference?.let { !paidAnother(it) } == true

/**
 * A resolução das intenções de venda seguras (E29 do M7): a lista, a confirmação e o encerramento (o Smart POS vem na
 * etapa seguinte da E29), tudo no `payments` (a §3.1 proíbe `payments → billing`); o `billing` reage ao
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
    fun confirm(
        intentId: PaymentIntentId,
        itemId: UUID,
        reason: String,
        approvalToken: String?,
    ): HeldIntentResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CONFIRM_HELD_INTENT, intentId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId)
        val item = reconciliation.item(itemId) ?: throw unknownItem()
        val run = providerRunOfItem(itemId, intent)
        val endToEndId = provenPayment(intent, item, holdReason)
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        val occurredAt = (item.providerOccurredAt ?: now).truncatedTo(ChronoUnit.MICROS)
        intent.markSucceeded(
            intent.providerReference,
            occurredAt.coerceIn(intent.createdAt, maxOf(intent.createdAt, now)),
            endToEndId,
        )
        try {
            intents.flush()
        } catch (e: DataIntegrityViolationException) {
            // A corrida no índice do `endToEndId` com outra intenção (D6): conflito, nunca 500.
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        events.publishEvent(intent.succeeded())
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
    ): HeldIntentResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(PaymentsAudit.CLOSE_HELD_INTENT, intentId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val (intent, holdReason) = lockedHeld(intentId)
        val reference = checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" }
        val run = reconciliation.run(runId) ?: throw unknownRun()
        requireProofRun(run, intent, holdReason)
        val items = reconciliation.itemsByOurReference(runId, reference)
        val paidAnother = paidAnotherOf(intent)
        if (items.any { paysIntent(it, intent, reference, paidAnother) }) throw proofMismatch()
        // O dinheiro sem dono: a transação da nossa referência com outro valor, que não paga outra intenção (D5).
        val money =
            items.firstOrNull {
                it.providerOurReference == reference &&
                    it.providerReference?.let { providerReference -> !paidAnother(providerReference) } == true
            }
        val outcome = authorization.requireOrApproval(action, approvalToken)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        intent.markFailed(CLOSED_CODE, now)
        intents.flush()
        events.publishEvent(intent.failed())
        return record(
            HeldIntentResolutionView(
                UuidV7.generate(),
                intentId.value,
                HeldIntentAction.CLOSED,
                holdReason,
                runId,
                money?.id,
                text,
                actor.current().userId.value,
                (outcome as? SensitiveAuthorization.ByApproval)?.approverId?.value,
                now,
                intent.status,
            ),
        )
    }

    /**
     * O motivo pelo qual a intenção está segura, por modo: o Pix pela divergência de confirmação (D1). O ramo do Smart
     * POS (`terminal_operation.held_reason`) entra com a consulta ao adquirente (Task 3 da E29).
     */
    internal fun heldReasonOf(intentId: PaymentIntentId): HeldReason? = resolutions.pixHoldReason(intentId.value)

    /**
     * A intenção travada (`FOR UPDATE`), segura e sem resolução: `404` se não existe, `409` se já resolvida (inclusive
     * pela corrida), `422` se não é uma venda segura pendente.
     */
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    private fun lockedHeld(intentId: PaymentIntentId): Pair<PaymentIntent, HeldReason> {
        val intent = intents.intentForUpdate(intentId) ?: throw notFound()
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
     * O item prova a intenção (D4)? Devolve o `endToEndId` a gravar (Pix). O ramo do Smart POS (a consulta ao
     * adquirente da D10) entra na Task 3 da E29; até lá, recusa.
     */
    private fun provenPayment(
        intent: PaymentIntent,
        item: ReconciliationItemView,
        holdReason: HeldReason,
    ): String {
        val reference = checkNotNull(intent.providerReference) { "Intenção segura sem referência do provedor" }
        val endToEndId = item.providerReference
        val proven =
            when (holdReason) {
                HeldReason.AMOUNT_MISMATCH, HeldReason.DUPLICATE_END_TO_END_ID -> {
                    endToEndId != null &&
                        PaymentIdentifiers.isEndToEndId(endToEndId) &&
                        paysIntent(item, intent, reference, paidAnotherOf(intent))
                }

                else -> {
                    false
                }
            }
        if (!proven) throw proofMismatch()
        return checkNotNull(endToEndId)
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

    /** Pix: o `endToEndId` já é o de outra intenção confirmada (D4); a regra do Smart POS entra com a Task 3. */
    private fun paidAnotherOf(intent: PaymentIntent): (String) -> Boolean =
        { reference ->
            intents.endToEndIdUsedByAnother(reference, intent.id)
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
        const val MIN_REASON = 3
        const val MAX_REASON = 500
    }
}
