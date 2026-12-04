package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.ProviderRequestStatus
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
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O caminho do dinheiro de uma intenção segura já final (E40 do M7): nada a devolver ([CLEARED]) ou devolvido fora do
 * servidor ([RETURNED_OUTSIDE]: no Pix, pelo banco; no Smart POS, no terminal). A lista pode crescer.
 */
enum class HeldIntentSettlementOutcome { CLEARED, RETURNED_OUTSIDE }

/** Uma intenção segura já final e sem resolução da E40 (a linha da lista). */
data class FinalHeldIntentView(
    val intentId: UUID,
    val provider: PaymentProviderCode,
    val method: HeldIntentMethod,
    val holdReason: HeldReason,
    val status: PaymentIntentStatus,
    val amount: Money,
    val createdAt: Instant,
)

/** A resolução gravada de uma intenção segura já final (E40 do M7). */
@Suppress("LongParameterList") // as colunas da resolução
data class HeldIntentSettlementView(
    val id: UUID,
    val intentId: UUID,
    val outcome: HeldIntentSettlementOutcome,
    val holdReason: HeldReason,
    val intentStatus: PaymentIntentStatus,
    val reconciliationItemId: UUID?,
    val reason: String,
    val resolvedBy: UUID,
    val approvedBy: UUID?,
    val resolvedAt: Instant,
)

/** A persistência da resolução das intenções seguras já finais (E40 do M7), na transação corrente: só `INSERT`. */
interface HeldIntentSettlementStore {
    /** Grava a resolução; uma por intenção (o índice único, inclusive na corrida, lança `DuplicateKeyException`). */
    fun add(settlement: HeldIntentSettlementView)

    /** Se a intenção [intentId] já tem a resolução da E40. */
    fun exists(intentId: UUID): Boolean

    /**
     * As intenções seguras já finais e sem resolução da E40, da mais nova à mais antiga, por cursor: o Pix encerrado
     * pela E29 com o item do dinheiro sem dono e a venda Smart POS com a operação segura.
     */
    fun finalHeld(
        after: UUID?,
        limit: Int,
    ): List<FinalHeldIntentView>
}

/**
 * A resolução das intenções seguras já finais (E40 do M7): a intenção `SUCCEEDED`, `EXPIRED` ou `FAILED` que segue
 * segura (o Pix que a E29 encerrou com dinheiro sem dono; a venda Smart POS que a verificação segurou depois de final,
 * como a order reembolsada fora do servidor) ganha uma resolução com motivo, trilha e aprovação, que registra o
 * caminho do dinheiro e tira o `held`. A intenção não muda (é final, RN-03) nem as marcas de "segura".
 *
 * - **Com o dinheiro sem dono da E29** (o Pix, que só entra assim, e a Smart POS encerrada com o item): só
 *   [HeldIntentSettlementOutcome.RETURNED_OUTSIDE], sem consulta. O dinheiro já foi provado pela execução da porta na
 *   E29 (o item fica na resolução dela e é copiado aqui); a devolução sai fora do servidor, e a aprovação de superior é
 *   o controle. Não há devolução integrada: a do `payments` exige a intenção confirmada.
 * - **Smart POS sem esse item:** o desfecho vem da consulta nova ao adquirente ([outcomeOf]), feita fora de transação
 *   pelo [HeldIntentSettlementActions]; o operador não o escolhe.
 *
 * Exige `payments.reconciliation.manage` e a permissão sensível `payments.heldIntents.resolve` ou a aprovação de um
 * superior (ação `payments.held-intent.settle`), como a E29. A intenção é lida `FOR UPDATE` e só a primeira resolução
 * vence (o índice único).
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da resolução e os passos de cada recusa
class HeldIntentSettlements(
    private val intents: PaymentIntentStore,
    private val settlements: HeldIntentSettlementStore,
    private val resolutions: HeldIntentResolutionStore,
    private val pixCharges: PixChargeStore,
    private val operations: TerminalOperationStore,
    private val requests: PaymentProviderRequestStore,
    private val cardTransactions: CardTransactionStore,
    private val refunds: PaymentRefundStore,
    private val authorization: Authorization,
    private val actor: CurrentActor,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /** As intenções seguras já finais e sem resolução, da mais nova à mais antiga, por cursor. */
    fun list(page: PageParams): CursorPage<FinalHeldIntentView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        return CursorPage.fromRows(settlements.finalHeld(after, page.limit + 1), page.limit) {
            PageCursor.of(it.intentId.toString())
        }
    }

    /**
     * A primeira fase, antes da consulta ao adquirente: as mesmas recusas da escrita, sem trava e sem consumir o
     * token, e a operação a consultar; `null` se a intenção não é Smart POS (o Pix não consulta nada).
     */
    @Transactional(readOnly = true)
    fun settlementTarget(
        intentId: PaymentIntentId,
        reason: String,
        approvalToken: String?,
    ): SmartPosTarget? {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        requireApprovalPath(sensitiveAction(intentId), approvalToken)
        validReason(reason)
        val (intent, holdReason) = lockedFinalHeld(intentId, lock = false)
        // Com o dinheiro sem dono provado pela E29, o desfecho não depende da order: nada a consultar.
        return if (holdReason.smartPos && moneyItemOf(intentId) == null) smartPosTarget(intent) else null
    }

    /**
     * Grava a resolução da intenção segura já final [intentId] com o desfecho que a prova dá (no Smart POS, a consulta
     * [consulted]). As recusas de regra vêm antes do consumo do token.
     */
    @Audited(PaymentsAudit.SETTLE_HELD_INTENT)
    @Transactional
    fun settle(
        intentId: PaymentIntentId,
        reason: String,
        approvalToken: String?,
        consulted: ConsultedOrders? = null,
    ): HeldIntentSettlementView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val action = sensitiveAction(intentId)
        requireApprovalPath(action, approvalToken)
        val text = validReason(reason)
        val (intent, holdReason) = lockedFinalHeld(intentId)
        // O dinheiro sem dono que a E29 provou (o item da resolução `CLOSED`) só sai devolvido fora do servidor: a
        // consulta à order não o desfaz (a order cancelada não mostra a transação de outro valor).
        val item = moneyItemOf(intentId)
        val outcome =
            if (item != null) {
                HeldIntentSettlementOutcome.RETURNED_OUTSIDE
            } else {
                outcomeOf(intent, smartPosTarget(intent), consulted)
            }
        val approval = authorization.requireOrApproval(action, approvalToken)
        val settlement =
            HeldIntentSettlementView(
                UuidV7.generate(),
                intentId.value,
                outcome,
                holdReason,
                intent.status,
                item,
                text,
                actor.current().userId.value,
                (approval as? SensitiveAuthorization.ByApproval)?.approverId?.value,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        try {
            settlements.add(settlement)
        } catch (e: DuplicateKeyException) {
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        // O motivo vai à trilha (sem número de cartão: o DTO o recusa); nunca a referência do provedor nem a order.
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
        return settlement
    }

    /**
     * O desfecho da venda Smart POS pela consulta ao adquirente: exatamente uma order (a gravada, ou a única achada
     * pela referência) da nossa referência, do nosso terminal, do valor da intenção e de venda automática, ou nenhuma.
     *
     * - Confirmada: a order aprovada pelo pagamento da nossa venda, ou reembolsada só pela nossa devolução (o valor do
     *   reembolso igual ao pedido ou confirmado), é [HeldIntentSettlementOutcome.CLEARED]; reembolsada fora do
     *   servidor (o pagamento nosso e o reembolso de outro valor), [HeldIntentSettlementOutcome.RETURNED_OUTSIDE].
     * - Vencida ou recusada: nenhuma order, ou a order cancelada ou recusada sem pagamento, é
     *   [HeldIntentSettlementOutcome.CLEARED]; reembolsada com o pagamento (o aprovado tardio devolvido no terminal),
     *   [HeldIntentSettlementOutcome.RETURNED_OUTSIDE].
     *
     * Aprovada e não devolvida na intenção não confirmada, ou ainda aberta: `422 HELD_INTENT_ORDER_NOT_FINAL` (o
     * operador estorna ou cancela no terminal e repete). O resto (outra order, outro valor, outro pagamento, a resposta
     * que não se entende): `422 HELD_INTENT_PROOF_MISMATCH`.
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount", "ThrowsCount") // um desfecho por situação da order
    private fun outcomeOf(
        intent: PaymentIntent,
        target: SmartPosTarget,
        consulted: ConsultedOrders?,
    ): HeldIntentSettlementOutcome {
        val orders = consulted?.orders ?: throw proofMismatch()
        val confirmed = intent.status == PaymentIntentStatus.SUCCEEDED
        // Sem a order gravada, a busca pela referência que só acha orders finais sem pagamento (ou nenhuma) prova que
        // nada foi cobrado, como o encerramento da E29.
        val allFinalWithoutPayment =
            orders.all {
                it.externalReference == target.reference && it.state in FINAL_WITHOUT_PAYMENT && it.payment == null
            }
        if (!confirmed && target.orderId == null && allFinalWithoutPayment) return HeldIntentSettlementOutcome.CLEARED
        if (orders.isEmpty()) throw proofMismatch()
        val order = orders.singleOrNull() ?: throw proofMismatch()
        val matches =
            order.externalReference == target.reference &&
                order.terminalRef == target.terminalRef &&
                (target.orderId == null || order.orderId == target.orderId) &&
                order.amount == intent.amount &&
                order.capture == TerminalCaptureMode.AUTOMATIC &&
                (order.payment?.amount ?: intent.amount) == intent.amount
        if (!matches) throw proofMismatch()
        val payment = order.payment
        val refund = order.refund
        return when {
            // O estorno em processamento: esperar e repetir.
            !order.final || refund?.state == ProviderRefundState.PROCESSING -> {
                throw orderNotFinal()
            }

            confirmed -> {
                val ours = cardTransactions.ofIntent(intent.id).mapNotNull { it.providerPaymentId }
                if (payment == null || payment.paymentId !in ours) throw proofMismatch()
                when {
                    order.state == TerminalOperationState.APPROVED && refund == null -> {
                        HeldIntentSettlementOutcome.CLEARED
                    }

                    order.state == TerminalOperationState.REFUNDED && refund != null -> {
                        if (refunds.committedAmount(intent.id) == refund.amount) {
                            HeldIntentSettlementOutcome.CLEARED
                        } else {
                            HeldIntentSettlementOutcome.RETURNED_OUTSIDE
                        }
                    }

                    else -> {
                        throw proofMismatch()
                    }
                }
            }

            order.state in FINAL_WITHOUT_PAYMENT && payment == null -> {
                HeldIntentSettlementOutcome.CLEARED
            }

            payment != null && refund != null && refund.state == ProviderRefundState.REFUNDED -> {
                HeldIntentSettlementOutcome.RETURNED_OUTSIDE
            }

            payment != null && refund == null -> {
                throw orderNotFinal()
            }

            else -> {
                throw proofMismatch()
            }
        }
    }

    /** A operação da intenção Smart POS: o terminal e a order gravada (o pedido `SENT` com a order). */
    private fun smartPosTarget(intent: PaymentIntent): SmartPosTarget {
        val operation =
            checkNotNull(operations.find(intent.id)) { "Intenção segura Smart POS sem operação de terminal" }
        val request = requests.find(operation.requestId)
        val orderId =
            request?.takeIf { it.status == ProviderRequestStatus.SENT }?.remoteRef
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
     * A intenção (travada `FOR UPDATE` na escrita), final e segura, sem resolução da E40: `404` se não existe, `409` se
     * já resolvida (inclusive pela corrida), `422` se não é uma intenção segura já final.
     */
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    private fun lockedFinalHeld(
        intentId: PaymentIntentId,
        lock: Boolean = true,
    ): Pair<PaymentIntent, HeldReason> {
        val intent = (if (lock) intents.intentForUpdate(intentId) else intents.intent(intentId)) ?: throw notFound()
        if (settlements.exists(intentId.value)) throw alreadyResolved()
        val holdReason = if (intent.status == PaymentIntentStatus.PENDING) null else finalHoldReason(intent)
        return intent to (holdReason ?: throw notHeld())
    }

    /** O item do dinheiro sem dono que a resolução `CLOSED` da E29 guardou, se houver. */
    private fun moneyItemOf(intentId: PaymentIntentId): UUID? =
        resolutions.of(intentId.value)?.takeIf { it.action == HeldIntentAction.CLOSED }?.reconciliationItemId

    /**
     * O motivo pelo qual a intenção final segue segura: no Pix, só a encerrada pela E29 com o item do dinheiro sem dono
     * (a prova da conciliação; a segura por outro caminho fica de fora); no Smart POS, a operação de venda segura.
     */
    private fun finalHoldReason(intent: PaymentIntent): HeldReason? {
        val id = intent.id
        val pix =
            resolutions
                .pixHoldReason(id.value)
                ?.takeIf { id in pixCharges.heldOf(listOf(id)) && moneyItemOf(id) != null }
        return pix ?: resolutions.smartPosHoldReason(id.value)?.takeIf { operations.find(id)?.held == true }
    }

    private fun sensitiveAction(intentId: PaymentIntentId) =
        SensitiveAction(
            PaymentsAudit.SETTLE_HELD_INTENT,
            PaymentsPermissions.HELD_INTENTS_RESOLVE,
            "payments.payment-intent:${intentId.value}",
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

    private fun notFound() =
        NotFoundException(PaymentsErrorCodes.PAYMENT_INTENT_NOT_FOUND, "A intenção de pagamento não existe.")

    private fun notHeld() =
        BusinessRuleException(
            PaymentsErrorCodes.PAYMENT_INTENT_NOT_HELD,
            "A intenção não é uma intenção segura já final: não há o que resolver aqui.",
        )

    private fun proofMismatch() =
        BusinessRuleException(
            PaymentsErrorCodes.HELD_INTENT_PROOF_MISMATCH,
            "A consulta ao adquirente não mostra a order desta intenção como a resolução exige; nada foi gravado.",
        )

    private fun orderNotFinal() =
        BusinessRuleException(
            PaymentsErrorCodes.HELD_INTENT_ORDER_NOT_FINAL,
            "A order ainda segura dinheiro no adquirente: estorne ou cancele no terminal e repita; nada foi gravado.",
        )

    private fun alreadyResolved() =
        ConflictException(
            PaymentsErrorCodes.PAYMENT_INTENT_ALREADY_RESOLVED,
            "A intenção segura já foi resolvida.",
        )

    private companion object {
        val FINAL_WITHOUT_PAYMENT = setOf(TerminalOperationState.CANCELED, TerminalOperationState.DECLINED)
        const val MIN_REASON = 3
        const val MAX_REASON = 500
    }
}
