package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.ExceptionClasses
import com.zeny.hotel.shared.PermissionDeniedException
import com.zeny.hotel.shared.ServicePrincipal
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * O aviso do webhook Pix de um provedor (D5 da E02 do M7; H3): só um gatilho autenticado, nunca a prova do pagamento.
 * Orquestrador **sem transação**:
 *
 * 1. o principal do realm `payments-webhook` precisa ser a credencial do webhook do provedor do caminho; outro
 *    provedor, credencial que já não existe ou outro realm: `403 ACCESS_DENIED`, sem marcar nada;
 * 2. os txids fora do padrão de cobrança (1 a 25 caracteres, do Pix recebido sem cobrança) são ignorados, e os
 *    repetidos contam uma vez; numa transação própria, a cadência das intenções do provedor com esses txids
 *    que estão `PENDING`, ou `EXPIRED` há no máximo `zeny.payments.pix.late-notice-window` e sem a divergência
 *    `PAID_AFTER_EXPIRY` (aviso tardio), ganha `requested_at` e `next_check_at` agora; as demais (desconhecidas,
 *    concluídas) são ignoradas, sem revelar se existem;
 * 3. depois que essa transação retorna (nunca num `afterCommit`), cada intenção marcada vai para o executor
 *    [CHECKS_EXECUTOR] ([PixChargeChecks.check]), uma vez só enquanto já estiver na fila ou em verificação; com ele
 *    cheio, o excedente fica marcado e o job o atende.
 *
 * O corpo do aviso nunca vai a log nem trilha; só o id da intenção vai ao log.
 */
@Service
@Suppress("LongParameterList") // as portas do aviso, o executor e o relógio
class PixWebhooks(
    private val settings: PaymentProviderSettingsStore,
    private val charges: PixChargeStore,
    private val checks: PixChargeChecks,
    @Qualifier(CHECKS_EXECUTOR) private val executor: Executor,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    /**
     * As intenções já na fila do executor ou em verificação: um aviso repetido do mesmo txid não enfileira outra
     * tarefa (a que está lá vai ler o estado atual). Cada uma sai no fim da tarefa, inclusive com exceção, ou quando o
     * executor a recusa.
     */
    private val inFlight: MutableSet<PaymentIntentId> = ConcurrentHashMap.newKeySet()

    /** Recebe o aviso do provedor [code] com os [txids] do corpo, autenticado como [principal]. */
    fun receive(
        principal: ServicePrincipal,
        code: PaymentProviderCode,
        txids: List<String>,
    ) {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O aviso do webhook Pix não pode rodar dentro de uma transação."
        }
        requireOwner(principal, code)
        // O txid do Pix recebido vai de 1 a 35 (API Pix do BCB); só o de uma cobrança (26 a 35) é nosso.
        val unique = txids.filter(ProviderIds::isTxid).toSet()
        if (unique.isEmpty()) return
        val now = now()
        val marked =
            transaction.execute {
                charges.markRequested(code, unique, now, now - properties.pix.lateNoticeWindow)
            }
        marked.forEach(::dispatch)
    }

    private fun requireOwner(
        principal: ServicePrincipal,
        code: PaymentProviderCode,
    ) {
        if (principal.realm != REALM || settings.webhookProviderOf(principal.id) != code) {
            throw PermissionDeniedException(ErrorCodes.ACCESS_DENIED, "Esta credencial não vale para este provedor.")
        }
    }

    private fun dispatch(intentId: PaymentIntentId) {
        if (!inFlight.add(intentId)) return
        try {
            executor.execute {
                try {
                    checkQuietly(intentId)
                } finally {
                    inFlight.remove(intentId)
                }
            }
        } catch (_: RejectedExecutionException) {
            inFlight.remove(intentId)
            log.warn("Pagamentos: verificações do webhook Pix ocupadas; a intenção {} fica para o job", intentId)
        }
    }

    private fun checkQuietly(intentId: PaymentIntentId) {
        try {
            checks.check(intentId)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            // O aviso continua marcado: o job tenta de novo. Só as classes, nunca a mensagem.
            log.warn(
                "Pagamentos: verificação da cobrança Pix da intenção {} falhou: {}",
                intentId,
                ExceptionClasses.chain(e),
            )
        }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** O nome do realm do webhook dos provedores de pagamento. */
        const val REALM = "payments-webhook"

        /** O executor qualificado das verificações disparadas pelo webhook. */
        const val CHECKS_EXECUTOR = "paymentsPixChecksExecutor"
    }
}
