package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.shared.ExceptionClasses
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
 * O aviso do webhook do terminal de um provedor (D1 da E22 do M7; H3): só um gatilho autenticado, nunca a prova do
 * pagamento. Orquestrador **sem transação**:
 *
 * 1. o principal do realm `payments-webhook` precisa ser a credencial do webhook do provedor do caminho
 *    ([requireWebhookOwner], a mesma do [PixWebhooks]); outro provedor, credencial que já não existe ou outro realm:
 *    `403 ACCESS_DENIED`, sem marcar nada;
 * 2. os ids fora do formato de order ([ProviderIds.isOrderId]) são ignorados e os repetidos contam uma vez; numa
 *    transação própria, marca a verificação das intenções do provedor cujo pedido gravou cada uma dessas orders
 *    ([TerminalOperationStore.markRequested]); as demais (a order desconhecida, de outro provedor, de intenção segura
 *    ou já concluída fora da janela do aviso tardio, e a de uma order cuja resposta de criação se perdeu, que só a
 *    conciliação acha) são ignoradas, sem revelar se existem;
 * 3. depois que essa transação retorna (nunca num `afterCommit`), cada intenção marcada vai para o executor
 *    [PixWebhooks.CHECKS_EXECUTOR] ([TerminalOperationChecks.check]), uma vez só enquanto já estiver na fila ou em
 *    verificação; com ele cheio (ele serve também o webhook Pix), o excedente fica marcado e o job o atende.
 *
 * O corpo do aviso nunca vai a log nem trilha; só o id da intenção vai ao log.
 */
@Service
@Suppress("LongParameterList") // as portas do aviso, o executor e o relógio
class TerminalWebhooks(
    private val settings: PaymentProviderSettingsStore,
    private val operations: TerminalOperationStore,
    private val checks: TerminalOperationChecks,
    @Qualifier(PixWebhooks.CHECKS_EXECUTOR) private val executor: Executor,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    /**
     * As intenções já na fila do executor ou em verificação: um aviso repetido da mesma order não enfileira outra
     * tarefa (a que está lá vai ler o estado atual). Cada uma sai no fim da tarefa, inclusive com exceção, ou quando o
     * executor a recusa.
     */
    private val inFlight: MutableSet<PaymentIntentId> = ConcurrentHashMap.newKeySet()

    /** Recebe o aviso do provedor [code] com os [orderIds] do corpo, autenticado como [principal]. */
    fun receive(
        principal: ServicePrincipal,
        code: PaymentProviderCode,
        orderIds: List<String>,
    ) {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O aviso do webhook do terminal não pode rodar dentro de uma transação."
        }
        settings.requireWebhookOwner(principal, code)
        val unique = orderIds.filter(ProviderIds::isOrderId).distinct()
        if (unique.isEmpty()) return
        val now = now()
        val marked =
            transaction.execute {
                unique.flatMap { orderId -> operations.markRequested(code, orderId, now) }
            }
        marked.distinct().forEach(::dispatch)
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
            log.warn("Pagamentos: verificações do webhook ocupadas; a intenção {} fica para o job", intentId)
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
                "Pagamentos: verificação da operação de terminal da intenção {} falhou: {}",
                intentId,
                ExceptionClasses.chain(e),
            )
        }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}
