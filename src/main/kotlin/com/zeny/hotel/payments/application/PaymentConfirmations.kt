package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Money
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O que o provedor diz de uma cobrança, já convertido da resposta dele (a conversão é uma função única do
 * `application`, usada pelo webhook e pela consulta).
 */
sealed interface ProviderObservation {
    /** Pago: o valor (positivo), o instante do pagamento no provedor e o `endToEndId` do Pix (padrão do BCB). */
    data class Paid(
        val amount: Money,
        val paidAt: Instant,
        val endToEndId: String,
    ) : ProviderObservation {
        init {
            require(amount.isPositive()) { "Valor pago não positivo" }
            require(PaymentIdentifiers.isEndToEndId(endToEndId)) { "endToEndId fora do padrão" }
        }
    }

    /** Recusado ou vencido no provedor, com o código estável (nunca o texto do provedor). */
    data class Failed(
        val code: String,
    ) : ProviderObservation {
        init {
            require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        }
    }

    /** Ainda sem pagamento. */
    data object StillPending : ProviderObservation
}

/** O que a confirmação fez com a intenção. */
sealed interface ConfirmationOutcome {
    /** Passou a `SUCCEEDED` agora; [PaymentSucceeded] foi para o outbox. */
    data object Confirmed : ConfirmationOutcome

    /** Já estava confirmada com a mesma prova (o mesmo `endToEndId` e o mesmo valor): nada mudou. */
    data object AlreadyConfirmed : ConfirmationOutcome

    /** Passou a `FAILED` agora; `PaymentFailed` foi para o outbox. */
    data object Failed : ConfirmationOutcome

    /** A observação não casou com a intenção: uma divergência gravada para a conciliação, a intenção intacta. */
    data class Discrepancy(
        val kind: ConfirmationDiscrepancyKind,
    ) : ConfirmationOutcome

    /** Nenhuma intenção do provedor com a referência: nada gravado. */
    data object Unknown : ConfirmationOutcome

    /** Nada a fazer: a observação não muda a intenção, que segue na [status] (ainda pendente, ou já concluída). */
    data class Unchanged(
        val status: PaymentIntentStatus,
    ) : ConfirmationOutcome
}

/** As divergências de confirmação, na transação corrente (*append-only*). */
interface ConfirmationDiscrepancyStore {
    fun add(discrepancy: ConfirmationDiscrepancy)

    /** Os `endToEndId` observados nas divergências do [kind] já gravadas para a intenção [intentId]. */
    fun observedEndToEndIds(
        intentId: PaymentIntentId,
        kind: ConfirmationDiscrepancyKind,
    ): List<String>

    /** Se alguma divergência do [kind] da intenção [intentId] já está gravada (E39 do M7). */
    fun recordedForIntent(
        intentId: PaymentIntentId,
        kind: ConfirmationDiscrepancyKind,
    ): Boolean

    /** Se a transação de cartão [cardTransactionId] já tem divergência (uma por transação, E39 do M7). */
    fun recordedForCardTransaction(cardTransactionId: UUID): Boolean

    /** Se a divergência do [kind] da devolução [refundId] já está gravada (D3 da E16 do M7). */
    fun recordedForRefund(
        refundId: UUID,
        kind: ConfirmationDiscrepancyKind,
    ): Boolean
}

/**
 * A confirmação posterior de uma intenção de provedor integrado (D2 da E01 do M7), chamada pelo webhook e pela
 * consulta (E02). Em transação própria, trava a intenção pela chave de confirmação (o provedor e a referência dele) e
 * aplica a observação: idempotente pelo `endToEndId`, uma intenção nunca publica dois [PaymentSucceeded], nem com duas
 * confirmações simultâneas (a segunda espera a trava e encontra a intenção confirmada). A observação que não casa vira
 * uma divergência gravada, nunca uma exceção ao chamador: inclusive o `endToEndId` que já confirmou outra intenção
 * (`DUPLICATE_END_TO_END_ID`, D8 da E02 do M7; o índice único parcial do banco cobre a corrida entre duas intenções).
 * A mesma observação vista de novo não grava outra divergência (uma por intenção, tipo e `endToEndId`). A recusa
 * sobre a intenção já confirmada é a divergência `FAILED_AFTER_SUCCESS` (E39 do M7), uma por intenção; sobre a vencida
 * ou a recusada, nada muda.
 * O instante da confirmação é o do pagamento, limitado a `[criação da intenção, agora]`.
 */
@Service
class PaymentConfirmations(
    private val intents: PaymentIntentStore,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val events: ApplicationEventPublisher,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Aplica a [observation] à intenção do [provider] com a [providerReference]. O `MANUAL` não tem confirmação
     * posterior (repete referência por desenho): `IllegalArgumentException`.
     */
    @Audited(PaymentsAudit.CONFIRM_INTENT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun confirm(
        provider: PaymentProviderCode,
        providerReference: String,
        observation: ProviderObservation,
    ): ConfirmationOutcome {
        require(provider != PaymentProviderCode.MANUAL) { "O MANUAL não tem confirmação posterior" }
        val intent = intents.intentForConfirmation(provider, providerReference)
        if (intent == null) {
            audit.noChanges()
            return ConfirmationOutcome.Unknown
        }
        audit.track(PaymentsAudit.PAYMENT_INTENT, intent.id.value) { intent.auditState() }
        val outcome =
            when (observation) {
                is ProviderObservation.Paid -> paid(intent, observation)
                is ProviderObservation.Failed -> failed(intent, observation)
                ProviderObservation.StillPending -> ConfirmationOutcome.Unchanged(intent.status)
            }
        intents.flush()
        return outcome
    }

    private fun paid(
        intent: PaymentIntent,
        paid: ProviderObservation.Paid,
    ): ConfirmationOutcome {
        val mismatch = mismatchOf(intent, paid)
        return when {
            mismatch != null && alreadyRecorded(intent, paid, mismatch) -> {
                // A mesma observação vista de novo (dois avisos, o aviso e o job, ou o job a cada rodada): uma linha
                // só, sem trilha nova.
                ConfirmationOutcome.Discrepancy(mismatch)
            }

            mismatch != null -> {
                val discrepancy = ConfirmationDiscrepancy.of(intent.id, mismatch, paid.amount, paid.endToEndId, now())
                audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
                discrepancies.add(discrepancy)
                ConfirmationOutcome.Discrepancy(mismatch)
            }

            intent.markSucceeded(intent.providerReference, succeededAt(intent, paid), paid.endToEndId) -> {
                events.publishEvent(intent.succeeded())
                ConfirmationOutcome.Confirmed
            }

            else -> {
                ConfirmationOutcome.AlreadyConfirmed
            }
        }
    }

    /** Se a divergência do [kind] deste pagamento já está gravada (lida sob a trava da intenção). */
    private fun alreadyRecorded(
        intent: PaymentIntent,
        paid: ProviderObservation.Paid,
        kind: ConfirmationDiscrepancyKind,
    ): Boolean = paid.endToEndId in discrepancies.observedEndToEndIds(intent.id, kind)

    /** Por que a observação paga não casa com a intenção; `null` se casa (a mesma prova, se já confirmada). */
    private fun mismatchOf(
        intent: PaymentIntent,
        paid: ProviderObservation.Paid,
    ): ConfirmationDiscrepancyKind? =
        when {
            intent.status == PaymentIntentStatus.EXPIRED -> {
                ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY
            }

            intent.status == PaymentIntentStatus.FAILED -> {
                ConfirmationDiscrepancyKind.PAID_AFTER_FAILURE
            }

            intent.status == PaymentIntentStatus.SUCCEEDED && intent.endToEndId != paid.endToEndId -> {
                ConfirmationDiscrepancyKind.DIFFERENT_END_TO_END_ID
            }

            intent.status == PaymentIntentStatus.PENDING && provesAnother(intent, paid) -> {
                ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID
            }

            paid.amount != intent.amount -> {
                ConfirmationDiscrepancyKind.AMOUNT_MISMATCH
            }

            else -> {
                null
            }
        }

    /** Se o pagamento já confirmou outra intenção (D8 da E02 do M7): um `endToEndId` prova uma intenção só. */
    private fun provesAnother(
        intent: PaymentIntent,
        paid: ProviderObservation.Paid,
    ): Boolean = intents.endToEndIdUsedByAnother(paid.endToEndId, intent.id)

    /**
     * O instante da confirmação: o do pagamento no provedor, limitado a `[criação da intenção, agora]` (D8 da E02 do
     * M7); o relógio do provedor não põe o pagamento antes da cobrança nem no futuro.
     */
    private fun succeededAt(
        intent: PaymentIntent,
        paid: ProviderObservation.Paid,
    ): Instant = micros(paid.paidAt).coerceIn(intent.createdAt, maxOf(intent.createdAt, now()))

    private fun failed(
        intent: PaymentIntent,
        failed: ProviderObservation.Failed,
    ): ConfirmationOutcome =
        when (intent.status) {
            PaymentIntentStatus.SUCCEEDED -> {
                failedAfterSuccess(intent)
            }

            PaymentIntentStatus.PENDING -> {
                intent.markFailed(failed.code, now())
                events.publishEvent(intent.failed())
                ConfirmationOutcome.Failed
            }

            else -> {
                ConfirmationOutcome.Unchanged(intent.status)
            }
        }

    /**
     * A recusa sobre a intenção já confirmada (E39 do M7): a intenção não muda; a divergência `FAILED_AFTER_SUCCESS`,
     * com o valor e a prova da intenção, é gravada uma vez (lida sob a trava da intenção; o índice único parcial cobre
     * o resto). O código do provedor não vai à divergência: ela não tem onde guardá-lo e ele não decide nada.
     */
    private fun failedAfterSuccess(intent: PaymentIntent): ConfirmationOutcome {
        val kind = ConfirmationDiscrepancyKind.FAILED_AFTER_SUCCESS
        if (!discrepancies.recordedForIntent(intent.id, kind)) {
            val discrepancy =
                ConfirmationDiscrepancy.failedAfterSuccess(
                    intent.id,
                    intent.amount,
                    intent.endToEndId,
                    now(),
                )
            audit.created(PaymentsAudit.CONFIRMATION_DISCREPANCY, discrepancy.id) { discrepancy.auditState() }
            discrepancies.add(discrepancy)
        }
        return ConfirmationOutcome.Discrepancy(kind)
    }

    private fun now(): Instant = micros(clock.instant())

    private fun micros(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)
}
