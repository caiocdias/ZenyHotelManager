package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.ProviderRequestStatus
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

    /** A intenção venceu sem pagamento (a expiração com prova entra na Task 3 da E02; aqui ainda não acontece). */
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

    /** Nada a consultar: intenção inexistente, concluída, sem cobrança enviada, ou vencida sem aviso tardio. */
    data object NotApplicable : PixCheckOutcome
}

/**
 * A verificação de uma cobrança Pix pela consulta ao provedor (D4 da E02 do M7), o único caminho que confirma (H3): o
 * webhook só a dispara, e o job (Task 3) a repete pela cadência. Roda **fora de transação** (a consulta ao provedor
 * nunca fica dentro de uma): lê a intenção, consulta `pixCharges(provedor da intenção).charge(txid)`, converte a
 * resposta por [ProviderObservations.fromCharge] e aplica por [PaymentConfirmations.confirm] (idempotente pelo
 * `endToEndId`, em transação própria). O copia-e-cola da resposta é ignorado.
 *
 * - Intenção `PENDING` com o pedido da cobrança `SENT`: consulta; paga, recusada ou removida, confirma; ativa, nada.
 * - Intenção `EXPIRED` com aviso pendente (aviso tardio, que o webhook só marca dentro da janela): consulta; paga vira
 *   a divergência `PAID_AFTER_EXPIRY`; senão, nada. Com a divergência já gravada, não consulta: só limpa o aviso.
 * - Qualquer outra (inexistente, concluída, pedido ainda não `SENT`): nada consultado
 *   ([PixCheckOutcome.NotApplicable]).
 *
 * Depois de cada consulta, a cadência anda: `checks + 1`, a próxima em `max(30 s, min(idade / 10, 30 min))` e o aviso
 * pendente limpo só se é de antes do início da verificação e a consulta respondeu. A falha da consulta vai ao log só
 * com a falha estável, sem corpo.
 */
@Service
@Suppress("LongParameterList") // as portas da verificação, o relógio e as transações
class PixChargeChecks(
    private val intents: PaymentIntentStore,
    private val charges: PixChargeStore,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val confirmations: PaymentConfirmations,
    private val providers: PaymentProviders,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }
    private val writes = TransactionTemplate(transactionManager)

    /** Verifica a cobrança da intenção [intentId] pela consulta ao provedor. Recusa uma transação ativa. */
    fun check(intentId: PaymentIntentId): PixCheckOutcome {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A verificação da cobrança Pix não pode rodar dentro de uma transação."
        }
        val startedAt = now()
        val target = reads.execute { targetOf(intentId) }
        val pix = target?.let { providers.pixCharges(it.provider) }
        return when {
            target == null || pix == null -> {
                PixCheckOutcome.NotApplicable
            }

            target.discrepancyRecorded -> {
                // Aviso tardio de uma cobrança cuja divergência já está gravada: nada a consultar; o aviso é atendido.
                writes.executeWithoutResult { charges.clearRequested(intentId, startedAt) }
                PixCheckOutcome.NotApplicable
            }

            else -> {
                consult(target, pix, startedAt)
            }
        }
    }

    /** Consulta o provedor, aplica o que ele diz e faz a cadência andar; a falha da consulta só vai ao log. */
    private fun consult(
        target: Target,
        pix: PixChargeProvider,
        startedAt: Instant,
    ): PixCheckOutcome {
        val outcome =
            try {
                val charge = pix.charge(target.txid, target.intentId.value.toString())
                apply(target, ProviderObservations.fromCharge(charge))
            } catch (e: PaymentProviderException) {
                log.warn(
                    "Pagamentos: verificação da cobrança Pix da intenção {} sem resposta: {}",
                    target.intentId,
                    e.failure,
                )
                PixCheckOutcome.QueryFailed(e.failure)
            }
        record(target, startedAt, served = outcome !is PixCheckOutcome.QueryFailed)
        return outcome
    }

    /** A intenção a consultar, com o que a verificação precisa; `null` se não há o que consultar. */
    private data class Target(
        val intentId: PaymentIntentId,
        val provider: PaymentProviderCode,
        val txid: String,
        val status: PaymentIntentStatus,
        val createdAt: Instant,
        val discrepancyRecorded: Boolean,
    )

    private fun targetOf(intentId: PaymentIntentId): Target? {
        val intent = intents.intent(intentId)
        val charge = intent?.let { charges.find(intentId) }
        if (intent == null || charge == null) return null
        val consult =
            when (intent.status) {
                PaymentIntentStatus.PENDING -> charge.requestStatus == ProviderRequestStatus.SENT
                PaymentIntentStatus.EXPIRED -> charges.checkOf(intentId)?.requestedAt != null
                else -> false
            }
        // Vencida: a divergência PAID_AFTER_EXPIRY já gravada encerra o aviso tardio (I1 da revisão da Task 2).
        val recorded =
            intent.status == PaymentIntentStatus.EXPIRED &&
                discrepancies
                    .observedEndToEndIds(intentId, ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY)
                    .isNotEmpty()
        return if (consult) {
            Target(intentId, intent.provider, charge.txid, intent.status, intent.createdAt, recorded)
        } else {
            null
        }
    }

    private fun apply(
        target: Target,
        observation: ProviderObservation,
    ): PixCheckOutcome =
        when {
            target.status == PaymentIntentStatus.EXPIRED && observation !is ProviderObservation.Paid -> {
                PixCheckOutcome.NotApplicable
            }

            observation == ProviderObservation.StillPending -> {
                PixCheckOutcome.StillPending
            }

            else -> {
                outcomeOf(confirmations.confirm(target.provider, target.txid, observation))
            }
        }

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
        target: Target,
        startedAt: Instant,
        served: Boolean,
    ) {
        val now = now()
        val age = Duration.between(target.createdAt, now)
        val delay = maxOf(MIN_CHECK_DELAY, minOf(age.dividedBy(AGE_DIVISOR), MAX_CHECK_DELAY))
        writes.executeWithoutResult { charges.recordCheck(target.intentId, startedAt, now + delay, served) }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /** A cadência (D6): a próxima verificação em `max(30 s, min(idade / 10, 30 min))`. */
        val MIN_CHECK_DELAY: Duration = Duration.ofSeconds(30)
        val MAX_CHECK_DELAY: Duration = Duration.ofMinutes(30)
        const val AGE_DIVISOR = 10L
    }
}
