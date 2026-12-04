package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Money
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** O que o provedor diz de uma devolução, já convertido da resposta dele. */
sealed interface RefundObservation {
    /** Devolvida no provedor. */
    data object Refunded : RefundObservation

    /** Não feita no provedor, com o código estável (nunca o texto do provedor). */
    data class NotDone(
        val code: String,
    ) : RefundObservation {
        init {
            require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        }
    }
}

/** O que a observação fez com a devolução. */
sealed interface RefundOutcome {
    /** Passou a `SUCCEEDED` agora; [PaymentRefunded] foi para o outbox. */
    data object Confirmed : RefundOutcome

    /** Passou a `FAILED` agora; [PaymentRefundFailed] foi para o outbox. */
    data object Failed : RefundOutcome

    /** A observação repete o estado da devolução, que segue na [status]: nada mudou. */
    data class Unchanged(
        val status: PaymentRefundStatus,
    ) : RefundOutcome

    /** A observação contraria o estado final da devolução: a divergência [kind] está gravada, a devolução intacta. */
    data class Discrepancy(
        val kind: ConfirmationDiscrepancyKind,
    ) : RefundOutcome
}

/**
 * A prova de que o pedido ao provedor de uma devolução nunca saiu, para recusá-la sem consultar (D4 da E16 do M7), no
 * molde do [ExpiryProof]: conferida sob a trava da linha do pedido [requestId]. O prazo (`unsent-timeout`) e a falta de
 * conexão são conferidos por quem verifica; aqui, só o pedido.
 */
sealed interface UnsentProof {
    val requestId: UUID

    /** O pedido está `PENDING` ou `DISMISSED` e sem a marca de escrita em curso: nada saiu, e nada mais vai sair. */
    data class NoMark(
        override val requestId: UUID,
    ) : UnsentProof

    /**
     * O pedido está `DISMISSED`, marcado no [environment] em que a consulta saiu, e o provedor provou que a devolução
     * não existe (`404` do recurso). Sem tomada vigente; a marca de outro ambiente não prova nada.
     */
    data class NotFound(
        override val requestId: UUID,
        val environment: PaymentProviderEnvironment,
    ) : UnsentProof
}

/** As devoluções na transação corrente. */
interface PaymentRefundStore {
    fun add(refund: PaymentRefund)

    /** A devolução sem trava; `null` se não existe. */
    fun refund(id: UUID): PaymentRefund?

    /** As devoluções de [ids] sem trava, numa consulta só (E33 do M7); as inexistentes ficam de fora. */
    fun refunds(ids: Collection<UUID>): List<PaymentRefund>

    /** A devolução com a linha travada (`SELECT … FOR UPDATE`), relida do banco; `null` se não existe. */
    fun refundForUpdate(id: UUID): PaymentRefund?

    /** A soma das devoluções pedidas ou confirmadas da intenção: o que já saiu, ou vai sair, do valor confirmado. */
    fun committedAmount(intentId: PaymentIntentId): Money

    fun flush()
}

/**
 * As devoluções de uma intenção confirmada (D3 da E01 do M7): o pedido, com a referência idempotente gerada pelo
 * servidor, e o resultado do provedor ([apply], D3 da E16 do M7), com um evento por transição ([PaymentRefunded] ou
 * [PaymentRefundFailed]). O envio do pedido ao provedor é da E14; a API pública, do `PaymentRefundOrders` (E16).
 * Duas devoluções simultâneas da mesma intenção se enfileiram pela trava da intenção e nunca passam do confirmado (o
 * banco confere de novo). Pedido, confirmação e recusa travam sempre a intenção antes da devolução (a mesma ordem, sem
 * impasse): duas confirmações simultâneas da mesma intenção se enfileiram, e a segunda já soma a primeira no total.
 */
@Service
@Suppress("TooManyFunctions", "LongParameterList") // um passo por transição; as portas da devolução
class PaymentRefunds(
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val requests: PaymentProviderRequestStore,
    private val connections: PaymentProviderConnectionSource,
    private val events: ApplicationEventPublisher,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede a devolução de [amount] (positivo) da intenção [intentId]: só até o disponível, que é o valor confirmado
     * menos as devoluções pedidas ou confirmadas (nada, se a intenção não está `SUCCEEDED`); acima,
     * `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`. Intenção inexistente: `IllegalArgumentException` (erro de programação).
     */
    @Audited(PaymentsAudit.REQUEST_REFUND)
    @Transactional
    fun request(
        intentId: PaymentIntentId,
        amount: Money,
    ): PaymentRefund {
        val intent = requireNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        val available =
            if (intent.status == PaymentIntentStatus.SUCCEEDED) {
                intent.amount - refunds.committedAmount(intent.id)
            } else {
                Money.ZERO
            }
        val refund = PaymentRefund.request(intent.id, amount, available, now())
        audit.created(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        refunds.add(refund)
        refunds.flush()
        return refund
    }

    /**
     * A soma das devoluções pedidas ou confirmadas da intenção [intentId], sem trava: o que já saiu, ou vai sair, do
     * valor confirmado. Quem decide por ela confere de novo sob a trava ([request]).
     */
    @Transactional(readOnly = true)
    fun committedAmount(intentId: PaymentIntentId): Money = refunds.committedAmount(intentId)

    /**
     * O provedor confirmou a devolução [refundId]: passa a `SUCCEEDED` e publica [PaymentRefunded] com o instante e o
     * total devolvido da intenção. Repetida, nada muda. Já recusada: `IllegalStateException`.
     */
    @Audited(PaymentsAudit.CONFIRM_REFUND)
    @Transactional
    fun confirm(
        refundId: UUID,
        now: Instant,
    ): PaymentRefund {
        val (intent, refund) = locked(refundId)
        if (refund.confirm(micros(now))) refunded(intent, refund)
        return refund
    }

    /**
     * O provedor recusou a devolução [refundId], com o [code] estável: passa a `FAILED`, o valor volta ao disponível e
     * [PaymentRefundFailed] vai para o outbox. Repetida, nada muda. Já confirmada: `IllegalStateException`.
     */
    @Audited(PaymentsAudit.FAIL_REFUND)
    @Transactional
    fun fail(
        refundId: UUID,
        code: String,
        now: Instant,
    ): PaymentRefund {
        val (intent, refund) = locked(refundId)
        if (refund.fail(code, micros(now))) failed(intent, refund)
        return refund
    }

    /**
     * Aplica à devolução [refundId] o que o provedor diz dela, [observed], visto em [now] (D3 da E16 do M7; ator: o
     * sistema). Pedida: `Refunded` a confirma e `NotDone` a recusa com o código, cada uma com o evento dela, como
     * [confirm] e [fail]. A mesma observação numa devolução já nesse estado: `Unchanged`, sem evento nem trilha. A
     * observação contrária a uma devolução em estado final (devolvida depois de recusada, não feita depois de
     * confirmada) não lança nem muda a devolução: grava uma divergência da devolução (uma por devolução e tipo; vista
     * de novo, não grava outra), com o valor dela e o `endToEndId` da intenção (nenhum na venda Smart POS, E24 do
     * M7), e devolve `Discrepancy`.
     */
    @Audited(PaymentsAudit.APPLY_REFUND)
    @Transactional
    fun apply(
        refundId: UUID,
        observed: RefundObservation,
        now: Instant,
    ): RefundOutcome {
        val (intent, refund) = locked(refundId)
        val at = micros(now)
        return when (observed) {
            RefundObservation.Refunded -> {
                when (refund.status) {
                    PaymentRefundStatus.REQUESTED -> {
                        refund.confirm(at)
                        refunded(intent, refund)
                        RefundOutcome.Confirmed
                    }

                    PaymentRefundStatus.SUCCEEDED -> {
                        RefundOutcome.Unchanged(refund.status)
                    }

                    PaymentRefundStatus.FAILED -> {
                        discrepancy(intent, refund, ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE, at)
                    }
                }
            }

            is RefundObservation.NotDone -> {
                when (refund.status) {
                    PaymentRefundStatus.REQUESTED -> {
                        refund.fail(observed.code, at)
                        failed(intent, refund)
                        RefundOutcome.Failed
                    }

                    PaymentRefundStatus.FAILED -> {
                        RefundOutcome.Unchanged(refund.status)
                    }

                    PaymentRefundStatus.SUCCEEDED -> {
                        discrepancy(intent, refund, ConfirmationDiscrepancyKind.NOT_DONE_AFTER_SUCCESS, at)
                    }
                }
            }
        }
    }

    /**
     * Recusa a devolução [refundId] pedida e nunca enviada, com o [code] estável e a [proof] de que o pedido ao
     * provedor não saiu (D4 da E16 do M7; ator: o sistema): trava o pedido, confere a prova, trava a intenção e a
     * devolução (nessa ordem, a da expiração da cobrança) e a recusa, com [PaymentRefundFailed] e uma só entrada de
     * trilha. Sem a prova, ou com a devolução já encerrada, nada muda e devolve `Unchanged`. O envio que tomar o pedido
     * depois cai em `REQUEST_INVALID`, porque a devolução já não está pedida.
     */
    @Audited(PaymentsAudit.FAIL_UNSENT_REFUND)
    @Transactional
    fun failUnsent(
        refundId: UUID,
        code: String,
        proof: UnsentProof,
    ): RefundOutcome {
        val at = now()
        if (!proofHolds(refundId, proof, at)) {
            audit.noChanges()
            val current = requireNotNull(refunds.refund(refundId)) { "Devolução $refundId inexistente" }
            return RefundOutcome.Unchanged(current.status)
        }
        val (intent, refund) = locked(refundId)
        return if (refund.status == PaymentRefundStatus.REQUESTED) {
            refund.fail(code, at)
            failed(intent, refund)
            RefundOutcome.Failed
        } else {
            RefundOutcome.Unchanged(refund.status)
        }
    }

    /** O pedido da [proof] é o da devolução e ainda não saiu (lido com a linha travada). */
    private fun proofHolds(
        refundId: UUID,
        proof: UnsentProof,
        now: Instant,
    ): Boolean {
        val request = requests.findForUpdate(proof.requestId)
        return request != null &&
            request.refundId == refundId &&
            when (proof) {
                is UnsentProof.NoMark -> {
                    !request.inFlight &&
                        request.status in setOf(ProviderRequestStatus.PENDING, ProviderRequestStatus.DISMISSED)
                }

                is UnsentProof.NotFound -> {
                    request.status == ProviderRequestStatus.DISMISSED &&
                        request.claimedUntil.let { it == null || it < now } &&
                        request.claimedEnvironment == proof.environment &&
                        // A consulta relê a conexão ao sair: só a vigente, no ambiente da marca, prova o `404`.
                        connections.current(request.provider)?.environment == request.claimedEnvironment
                }
            }
    }

    /**
     * Se a recusa da devolução [refundId] está provada (E32 do M7), para o reembolso manual do `billing`: a devolução
     * `FAILED` com um dos [DEFINITIVE_REFUSALS] e sem a divergência `REFUNDED_AFTER_FAILURE` (o provedor ou o terminal
     * devolveram depois da recusa). Devolução inexistente: `false`. Leitura sem trava e sem trilha: a devolução
     * `FAILED` nunca volta a ser pedida, e a divergência só se acrescenta.
     */
    @Transactional(readOnly = true)
    fun refusalProven(refundId: UUID): Boolean {
        val refund = refunds.refund(refundId) ?: return false
        return refund.status == PaymentRefundStatus.FAILED &&
            refund.failureCode in DEFINITIVE_REFUSALS &&
            !discrepancies.recordedForRefund(refund.id, ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)
    }

    /** A devolução acabou de passar a `SUCCEEDED`: grava e publica [PaymentRefunded]. */
    private fun refunded(
        intent: PaymentIntent,
        refund: PaymentRefund,
    ) {
        refunds.flush()
        events.publishEvent(
            PaymentRefunded(
                intent.id.value,
                refund.id,
                intent.purpose.value,
                intent.target.type,
                intent.target.id,
                refund.amount,
                intents.refundedAmount(intent.id),
                checkNotNull(refund.succeededAt),
            ),
        )
    }

    /** A devolução acabou de passar a `FAILED`: grava e publica [PaymentRefundFailed]. */
    private fun failed(
        intent: PaymentIntent,
        refund: PaymentRefund,
    ) {
        refunds.flush()
        events.publishEvent(
            PaymentRefundFailed(
                intent.id.value,
                refund.id,
                intent.purpose.value,
                intent.target.type,
                intent.target.id,
                refund.amount,
                checkNotNull(refund.failureCode),
                checkNotNull(refund.failedAt),
            ),
        )
    }

    /**
     * A divergência [kind] da devolução, gravada se ainda não existe (lida sob a trava da intenção e da devolução; o
     * índice único do banco é a rede). A devolução não muda.
     */
    private fun discrepancy(
        intent: PaymentIntent,
        refund: PaymentRefund,
        kind: ConfirmationDiscrepancyKind,
        at: Instant,
    ): RefundOutcome {
        if (!discrepancies.recordedForRefund(refund.id, kind)) {
            // A venda Smart POS (E24 do M7) não tem `endToEndId`: a divergência vai sem ele.
            val discrepancy =
                ConfirmationDiscrepancy.ofRefund(intent.id, kind, refund.amount, intent.endToEndId, at, refund.id)
            audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
            discrepancies.add(discrepancy)
        }
        return RefundOutcome.Discrepancy(kind)
    }

    /**
     * A intenção e a devolução [id], travadas nessa ordem (a do [request]). A intenção da devolução nunca muda, então
     * lê-la antes da trava é seguro; a devolução é relida depois, já travada.
     */
    private fun locked(id: UUID): Pair<PaymentIntent, PaymentRefund> {
        val intentId = requireNotNull(refunds.refund(id)) { "Devolução $id inexistente" }.intentId
        val intent = checkNotNull(intents.intentForUpdate(intentId)) { "Intenção de pagamento $intentId inexistente" }
        val refund = checkNotNull(refunds.refundForUpdate(id)) { "Devolução $id inexistente" }
        audit.track(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        return intent to refund
    }

    private fun now(): Instant = micros(clock.instant())

    private fun micros(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /**
         * As recusas que provam que a devolução não sai mais (E32 do M7): o provedor disse que não fez
         * (`PROVIDER_NOT_DONE`), o terminal reportou a recusa do estorno TEF (`TEF_REFUND_DECLINED`) e
         * o pedido dispensado com a prova de que não saiu ou de que o recurso não existe (`REQUEST_DISMISSED`). Fora:
         * `TEF_REFUND_EXPIRED` (o terminal pode ter estornado sem o reporte) e `REQUEST_NOT_SENT` (sem conexão; a
         * devolução integrada volta a valer com ela).
         */
        val DEFINITIVE_REFUSALS =
            setOf(RefundChecks.NOT_DONE, TefRefundReports.DECLINED_CODE, RefundChecks.REQUEST_DISMISSED)
    }
}
