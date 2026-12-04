package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ExceptionClasses
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** O que uma verificação da cobrança Pix pela consulta ao provedor fez (D4 da E02 do M7). */
sealed interface PixCheckOutcome {
    /** A intenção passou a `SUCCEEDED` agora; `PaymentSucceeded` foi para o outbox. */
    data object Confirmed : PixCheckOutcome

    /** Já estava confirmada com a mesma prova: nada mudou. */
    data object AlreadyConfirmed : PixCheckOutcome

    /** A cobrança foi removida no provedor: a intenção passou a `FAILED` agora. */
    data object Failed : PixCheckOutcome

    /** A intenção venceu sem pagamento agora, com prova (D4 da E02 do M7). */
    data object Expired : PixCheckOutcome

    /** O provedor diz que a cobrança segue sem pagamento. */
    data object StillPending : PixCheckOutcome

    /** O pagamento não casou com a intenção (inclusive pago depois de vencida): divergência gravada, sem evento. */
    data class Discrepancy(
        val kind: ConfirmationDiscrepancyKind,
    ) : PixCheckOutcome

    /** A consulta falhou: nada gravado na intenção; a cadência segue e o aviso pendente fica. */
    data class QueryFailed(
        val failure: ProviderFailure,
    ) : PixCheckOutcome

    /**
     * Nada a consultar: intenção inexistente ou concluída, cobrança ainda não enviada e não vencida, vencida sem aviso
     * tardio (ou com ele fora da janela, ou com a divergência já gravada), ou provedor sem a capacidade.
     */
    data object NotApplicable : PixCheckOutcome
}

/** Quantas cobranças uma execução do job verificou, e o que aconteceu com elas (D6 da E02 do M7). */
data class PixCheckRun(
    val checked: Int = 0,
    val confirmed: Int = 0,
    val expired: Int = 0,
    val queryFailed: Int = 0,
    val errors: Int = 0,
)

/**
 * A verificação de uma cobrança Pix pela consulta ao provedor (D4 a D6 da E02 do M7), o único caminho que confirma
 * (H3): o webhook só a dispara, e o job `payments-pix-checks` a repete pela cadência ([checkDue]). Roda **fora de
 * transação** (a consulta ao provedor nunca fica dentro de uma): lê a intenção, consulta
 * `pixCharges(provedor da intenção).charge(txid)`, converte a resposta por [ProviderObservations.fromCharge] e aplica
 * por [PaymentConfirmations.confirm] (idempotente pelo `endToEndId`, em transação própria) ou vence a intenção pelo
 * [PaymentIntentService.expire], sempre com prova. O copia-e-cola da resposta é ignorado.
 *
 * - Intenção `PENDING` com o pedido `SENT`: consulta; paga, recusada ou removida, confirma; ativa e vencida além da
 *   margem (`zeny.payments.pix.expiry-grace`), vence ([ExpiryProof.NotPaid]); senão, nada.
 * - Intenção `PENDING` com o pedido marcado (escrita em curso) e nunca `SENT`: só depois da validade mais a margem e
 *   com a marca no ambiente atual do provedor (noutro, espera sem consultar), consulta pelo `txid`; `404` do recurso
 *   prova que não existe e vence ([ExpiryProof.NotFound]); paga confirma; ativa vence como acima; outra falha espera.
 * - Intenção `PENDING` com o pedido sem marca e nunca `SENT` (sem conexão, `FAILED` local, `DISMISSED`) e vencida:
 *   vence sem consultar ([ExpiryProof.NeverSent]), conferido sob a trava do pedido.
 * - Intenção `EXPIRED` com aviso pendente dentro da `late-notice-window`: consulta; paga vira a divergência
 *   `PAID_AFTER_EXPIRY`; senão, nada. Com a divergência já gravada ou fora da janela, só limpa o aviso.
 * - Pendente ainda não vencida e não enviada: nada consultado, e a cadência anda (o aviso, se houver, fica).
 * - Pendente com divergência que a segura (`AMOUNT_MISMATCH`, `DUPLICATE_END_TO_END_ID`): sai da verificação
 *   automática (nem consulta nem vence; o aviso é limpo), à espera da conciliação (E05).
 *
 * Depois de cada consulta, a cadência anda: `checks + 1`, a próxima em `max(piso, min(idade / 10, 30 min))`, com o
 * piso em `zeny.payments.pix.min-check-delay` (30 s), e o aviso pendente limpo só se é de antes do início da
 * verificação e a consulta respondeu. A falha da consulta vai ao log só com a falha estável, sem corpo.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da verificação; um passo por caminho
class PixChargeChecks(
    private val intents: PaymentIntentStore,
    private val charges: PixChargeStore,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val confirmations: PaymentConfirmations,
    private val expirations: PaymentIntentService,
    private val providers: PaymentProviders,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }
    private val writes = TransactionTemplate(transactionManager)

    /**
     * Verifica as cobranças devidas pela cadência (D6), até `zeny.payments.pix.checks.batch-size`, as mais atrasadas
     * primeiro; com `zeny.payments.pix.polling-enabled` falso, só as avisadas pelo webhook e as vencidas. Cada uma é
     * isolada: uma exceção vai ao log só com as classes, e a cadência dela anda pelo prazo máximo (não toma a vez das
     * outras). Recusa uma transação ativa.
     */
    fun checkDue(): PixCheckRun {
        requireNoTransaction()
        val pix = properties.pix
        val due = reads.execute { charges.dueChecks(now(), pix.checks.batchSize, pix.pollingEnabled) }
        return due.fold(PixCheckRun()) { run, intentId -> run.with(isolated(intentId)) }
    }

    /** Verifica a cobrança da intenção [intentId] pela consulta ao provedor. Recusa uma transação ativa. */
    fun check(intentId: PaymentIntentId): PixCheckOutcome {
        requireNoTransaction()
        val startedAt = now()
        val state = reads.execute { stateOf(intentId) } ?: return withoutCharge(intentId, startedAt)
        return when (val step = stepOf(state, startedAt)) {
            is Step.Skip -> skip(state, step, startedAt)
            Step.ExpireUnsent -> expireUnsent(state, startedAt)
            is Step.Consult -> consult(state, step, startedAt)
        }
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A verificação da cobrança Pix não pode rodar dentro de uma transação."
        }

    /**
     * A intenção não existe ou não tem o pedido da cobrança Pix: nada a consultar. Uma linha de cadência órfã é adiada
     * pelo prazo máximo, para não tomar a vez das outras a cada rodada; o log leva só o id.
     */
    private fun withoutCharge(
        intentId: PaymentIntentId,
        startedAt: Instant,
    ): PixCheckOutcome {
        val orphan =
            writes.execute {
                charges.checkOf(intentId)?.also {
                    charges.recordCheck(intentId, startedAt, startedAt + MAX_CHECK_DELAY, served = false)
                } != null
            } == true
        if (orphan) log.warn("Pagamentos: cadência da intenção {} sem cobrança Pix; adiada", intentId)
        return PixCheckOutcome.NotApplicable
    }

    @Suppress("TooGenericExceptionCaught") // cada cobrança é isolada: a falha de uma não para as demais
    private fun isolated(intentId: PaymentIntentId): PixCheckOutcome? =
        try {
            check(intentId)
        } catch (e: RuntimeException) {
            log.warn(
                "Pagamentos: verificação da cobrança Pix da intenção {} falhou ({})",
                intentId,
                ExceptionClasses.chain(e),
            )
            postponeAfterError(intentId)
            null
        }

    @Suppress("TooGenericExceptionCaught") // o adiamento é o melhor esforço: a falha só vai ao log
    private fun postponeAfterError(intentId: PaymentIntentId) {
        try {
            val now = now()
            writes.executeWithoutResult { charges.recordCheck(intentId, now, now + MAX_CHECK_DELAY, served = false) }
        } catch (e: RuntimeException) {
            log.warn("Pagamentos: cadência da intenção {} não adiada ({})", intentId, ExceptionClasses.chain(e))
        }
    }

    /** O que a verificação precisa da intenção, da cobrança e da cadência; `null` se não é uma cobrança Pix. */
    private data class ChargeState(
        val intentId: PaymentIntentId,
        val provider: PaymentProviderCode,
        val status: PaymentIntentStatus,
        val createdAt: Instant,
        val expiresAt: Instant?,
        val expiredAt: Instant?,
        val charge: PixChargeRecord,
        val requestedAt: Instant?,
        val discrepancyRecorded: Boolean,
        val held: Boolean,
    )

    private fun stateOf(intentId: PaymentIntentId): ChargeState? {
        val intent = intents.intent(intentId)
        val charge = intent?.let { charges.find(intentId) }
        if (intent == null || charge == null) return null
        // Vencida: a divergência PAID_AFTER_EXPIRY já gravada encerra o aviso tardio (I1 da revisão da Task 2).
        val recorded =
            intent.status == PaymentIntentStatus.EXPIRED &&
                discrepancies
                    .observedEndToEndIds(intentId, ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY)
                    .isNotEmpty()
        // Pendente com uma divergência que a segura: sai da verificação automática (I1 da revisão da Task 3).
        val held =
            intent.status == PaymentIntentStatus.PENDING &&
                ConfirmationDiscrepancyKind.HOLDING_PENDING.any {
                    discrepancies.observedEndToEndIds(intentId, it).isNotEmpty()
                }
        return ChargeState(
            intentId,
            intent.provider,
            intent.status,
            intent.createdAt,
            intent.expiresAt,
            intent.expiredAt,
            charge,
            charges.checkOf(intentId)?.requestedAt,
            recorded,
            held,
        )
    }

    /** O passo da verificação. */
    private sealed interface Step {
        /** Nada a consultar: [clearNotice] limpa o aviso pendente; [postpone] faz a cadência andar. */
        data class Skip(
            val clearNotice: Boolean,
            val postpone: Boolean,
        ) : Step

        /** Vence sem consultar: o pedido nunca saiu. */
        data object ExpireUnsent : Step

        /**
         * Consulta o provedor. [expiryDue]: vencida além da margem (ativa vence); [notFoundProves]: o pedido não está
         * `SENT`, e o `404` do recurso prova que a cobrança não existe.
         */
        data class Consult(
            val expiryDue: Boolean,
            val notFoundProves: Boolean,
        ) : Step
    }

    private fun stepOf(
        state: ChargeState,
        now: Instant,
    ): Step =
        when {
            // Segurada por divergência (valor diferente, pagamento de outra intenção): o dinheiro chegou; nem consulta
            // nem vence, à espera da conciliação (E05).
            state.held -> Step.Skip(clearNotice = true, postpone = false)

            state.status == PaymentIntentStatus.PENDING -> pendingStepOf(state, now)

            state.status == PaymentIntentStatus.EXPIRED -> lateStepOf(state, now)

            else -> Step.Skip(clearNotice = true, postpone = false)
        }

    private fun pendingStepOf(
        state: ChargeState,
        now: Instant,
    ): Step {
        val expiresAt = state.expiresAt ?: return Step.Skip(clearNotice = false, postpone = true)
        val beyondGrace = now >= expiresAt + properties.pix.expiryGrace
        return when {
            state.charge.requestStatus == ProviderRequestStatus.SENT -> {
                Step.Consult(expiryDue = beyondGrace, notFoundProves = false)
            }

            state.charge.requestInFlight -> {
                // A consulta sai no ambiente atual do provedor: com a marca de outro ambiente ela não prova nada (o
                // recurso está no outro), e a cobrança espera (I1 da revisão final da E02).
                if (beyondGrace && state.charge.markedInProviderEnvironment()) {
                    Step.Consult(expiryDue = true, notFoundProves = true)
                } else {
                    Step.Skip(clearNotice = false, postpone = true)
                }
            }

            now >= expiresAt -> {
                Step.ExpireUnsent
            }

            else -> {
                Step.Skip(clearNotice = false, postpone = true)
            }
        }
    }

    /** O aviso tardio de uma intenção vencida: consulta só dentro da janela e sem a divergência já gravada. */
    private fun lateStepOf(
        state: ChargeState,
        now: Instant,
    ): Step {
        val expiredAt = state.expiredAt
        return when {
            state.requestedAt == null -> {
                Step.Skip(clearNotice = false, postpone = false)
            }

            state.discrepancyRecorded || expiredAt == null || expiredAt < now - properties.pix.lateNoticeWindow -> {
                Step.Skip(clearNotice = true, postpone = false)
            }

            else -> {
                Step.Consult(expiryDue = false, notFoundProves = false)
            }
        }
    }

    private fun skip(
        state: ChargeState,
        step: Step.Skip,
        startedAt: Instant,
    ): PixCheckOutcome {
        if (step.clearNotice) writes.executeWithoutResult { charges.clearRequested(state.intentId, startedAt) }
        if (step.postpone) record(state, startedAt, served = false)
        return PixCheckOutcome.NotApplicable
    }

    private fun expireUnsent(
        state: ChargeState,
        startedAt: Instant,
    ): PixCheckOutcome {
        val expired = expirations.expire(state.intentId, ExpiryProof.NeverSent(state.charge.requestId))
        record(state, startedAt, served = expired)
        return if (expired) PixCheckOutcome.Expired else PixCheckOutcome.NotApplicable
    }

    /** Consulta o provedor, aplica o que ele diz e faz a cadência andar; a falha da consulta só vai ao log. */
    private fun consult(
        state: ChargeState,
        step: Step.Consult,
        startedAt: Instant,
    ): PixCheckOutcome {
        val pix = providers.pixCharges(state.provider)
        if (pix == null) {
            record(state, startedAt, served = false)
            return PixCheckOutcome.NotApplicable
        }
        val outcome =
            try {
                val charge = pix.charge(state.charge.txid, state.intentId.value.toString())
                apply(state, step, ProviderObservations.fromCharge(charge))
            } catch (e: PaymentProviderException) {
                queryFailed(state, step, e.failure)
            }
        record(state, startedAt, served = outcome !is PixCheckOutcome.QueryFailed)
        return outcome
    }

    private fun queryFailed(
        state: ChargeState,
        step: Step.Consult,
        failure: ProviderFailure,
    ): PixCheckOutcome {
        if (failure == ProviderFailure.NOT_FOUND && step.notFoundProves && step.expiryDue) {
            return expired(state, ExpiryProof.NotFound(state.charge.requestId))
        }
        log.warn("Pagamentos: verificação da cobrança Pix da intenção {} sem resposta: {}", state.intentId, failure)
        return PixCheckOutcome.QueryFailed(failure)
    }

    private fun apply(
        state: ChargeState,
        step: Step.Consult,
        observation: ProviderObservation,
    ): PixCheckOutcome =
        when {
            state.status == PaymentIntentStatus.EXPIRED && observation !is ProviderObservation.Paid -> {
                // Aviso tardio de uma cobrança que o provedor diz não paga: nada a registrar; o aviso é atendido.
                PixCheckOutcome.NotApplicable
            }

            observation == ProviderObservation.StillPending -> {
                if (step.expiryDue) expired(state, ExpiryProof.NotPaid) else PixCheckOutcome.StillPending
            }

            else -> {
                outcomeOf(confirmations.confirm(state.provider, state.charge.txid, observation))
            }
        }

    /** Vence com a [proof]; se outra verificação mudou a intenção no meio, nada muda. */
    private fun expired(
        state: ChargeState,
        proof: ExpiryProof,
    ): PixCheckOutcome =
        if (expirations.expire(state.intentId, proof)) PixCheckOutcome.Expired else PixCheckOutcome.NotApplicable

    private fun outcomeOf(confirmation: ConfirmationOutcome): PixCheckOutcome =
        when (confirmation) {
            ConfirmationOutcome.Confirmed -> {
                PixCheckOutcome.Confirmed
            }

            ConfirmationOutcome.AlreadyConfirmed -> {
                PixCheckOutcome.AlreadyConfirmed
            }

            ConfirmationOutcome.Failed -> {
                PixCheckOutcome.Failed
            }

            is ConfirmationOutcome.Discrepancy -> {
                PixCheckOutcome.Discrepancy(confirmation.kind)
            }

            ConfirmationOutcome.Unknown -> {
                PixCheckOutcome.NotApplicable
            }

            is ConfirmationOutcome.Unchanged -> {
                if (confirmation.status == PaymentIntentStatus.PENDING) {
                    PixCheckOutcome.StillPending
                } else {
                    PixCheckOutcome.NotApplicable
                }
            }
        }

    private fun record(
        state: ChargeState,
        startedAt: Instant,
        served: Boolean,
    ) {
        val now = now()
        val age = Duration.between(state.createdAt, now)
        val delay = maxOf(properties.pix.minCheckDelay, minOf(age.dividedBy(AGE_DIVISOR), MAX_CHECK_DELAY))
        writes.executeWithoutResult { charges.recordCheck(state.intentId, startedAt, now + delay, served) }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun PixChargeRecord.markedInProviderEnvironment(): Boolean =
        requestEnvironment != null && requestEnvironment == providerEnvironment

    private fun PixCheckRun.with(outcome: PixCheckOutcome?): PixCheckRun =
        when (outcome) {
            null -> copy(checked = checked + 1, errors = errors + 1)
            PixCheckOutcome.Confirmed -> copy(checked = checked + 1, confirmed = confirmed + 1)
            PixCheckOutcome.Expired -> copy(checked = checked + 1, expired = expired + 1)
            is PixCheckOutcome.QueryFailed -> copy(checked = checked + 1, queryFailed = queryFailed + 1)
            else -> copy(checked = checked + 1)
        }

    private companion object {
        /** A cadência (D6): a próxima em `max(piso, min(idade / 10, 30 min))`; o piso é `min-check-delay`. */
        val MAX_CHECK_DELAY: Duration = Duration.ofMinutes(30)
        const val AGE_DIVISOR = 10L
    }
}
