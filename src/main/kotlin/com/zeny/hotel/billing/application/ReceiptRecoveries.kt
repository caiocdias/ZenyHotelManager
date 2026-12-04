package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.notifications.NotificationRecipients
import com.zeny.hotel.notifications.NotificationsApi
import com.zeny.hotel.notifications.NotificationsTypes
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentsApi
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** O que o registro de uma intenção paga fez com o pedido de recebimento dela (M7 E34). */
enum class ReceiptRecovery(
    /** Se o `billing` recusou registrar: nada foi lançado e o pedido segue aguardando o pagamento. */
    val refused: Boolean,
) {
    /** O pagamento nasceu no turno da H4 e o pedido ficou `RECORDED`. */
    RECORDED(false),

    /** Sem turno aberto de quem pediu, ou com a conta encerrada: o pedido ficou "a alocar". */
    UNALLOCATED(false),

    /** O pedido já não aguardava o pagamento (o evento chegou antes): nada mudou. */
    UNCHANGED(false),

    /** O valor pago não é o do pedido. */
    AMOUNT_MISMATCH(true),

    /** A intenção já tem pagamento na conta sem o pedido registrado. */
    PAYMENT_EXISTS(true),

    /** O pedido de cartão não tem a venda aprovada gravada no `payments`. */
    SALE_MISSING(true),
}

/**
 * A busca das intenções pagas sem pagamento na conta (M7 E34, D11 da E05). O `PaymentSucceeded` abandonado no outbox
 * (24 h de reenvio, ADR 0008) ou recusado pelo `billing` deixa a intenção `SUCCEEDED` e o pedido de recebimento
 * `AWAITING_PAYMENT`, e a conciliação diz `MATCHED`. [run] percorre os pedidos que aguardam o pagamento em páginas de
 * [PAGE_SIZE], lê as intenções deles numa chamada à `PaymentsApi` por página (sem aresta nova) e registra cada
 * intenção `SUCCEEDED` há mais de `zeny.billing.receipt-recovery.min-age` (padrão 10 min, para não correr com o evento
 * que ainda está a caminho) pelo [ReceiptRequestService.recover], numa transação por intenção: uma falha (corrida,
 * deadlock) só vai ao log e a próxima execução tenta de novo.
 *
 * A recusa do `billing` (valor diferente, pagamento já existente, cartão sem venda) não lança nada: vai ao log `WARN`
 * (só ids e o código) e a um alerta `notifications.integration-failure` a quem tem `billing.shifts.review`, só com a
 * contagem por código, uma vez por pedido enquanto o processo vive (um reinício alerta de novo; custo aceito, sem
 * tabela nova). Não é `@Transactional`: cada registro abre a sua.
 */
@Component
@Suppress("LongParameterList") // as portas da busca, o relógio e as duas transações
class ReceiptRecoveries(
    private val receipts: ReceiptRequestStore,
    private val service: ReceiptRequestService,
    private val payments: PaymentsApi,
    private val notifications: NotificationsApi,
    private val clock: Clock,
    @param:Value("\${zeny.billing.receipt-recovery.min-age}") private val minAge: Duration,
    transactionManager: PlatformTransactionManager,
) {
    private val readTransaction =
        TransactionTemplate(transactionManager).apply {
            isReadOnly = true
        }
    private val alertTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
    private val alerted: MutableSet<ReceiptRequestId> = ConcurrentHashMap.newKeySet()

    /** Uma rodada da busca; devolve quantos pedidos saíram de `AWAITING_PAYMENT`. */
    @Suppress("TooGenericExceptionCaught") // uma intenção que falha não para as outras
    fun run(): Int {
        val cutoff = clock.instant() - minAge
        val refusals = mutableMapOf<ReceiptRequestId, ReceiptRecovery>()
        val failed = mutableSetOf<ReceiptRequestId>()
        var settled = 0
        var after: ReceiptRequestId? = null
        do {
            val page = checkNotNull(readTransaction.execute { receipts.awaitingPayment(after?.value, PAGE_SIZE) })
            after = page.lastOrNull()?.id
            val intents =
                if (page.isEmpty()) emptyMap() else payments.intents(page.map { PaymentIntentId(it.paymentIntentId) })
            val paid =
                page.mapNotNull { receipt ->
                    intents[PaymentIntentId(receipt.paymentIntentId)]
                        ?.takeIf { it.status == PaymentIntentStatus.SUCCEEDED && paidBefore(it.succeededAt, cutoff) }
                        ?.let { receipt to it }
                }
            for ((receipt, intent) in paid) {
                try {
                    val outcome = service.recover(intent)
                    when {
                        outcome.refused -> refusals[receipt.id] = outcome
                        outcome != ReceiptRecovery.UNCHANGED -> settled++
                    }
                } catch (e: Exception) {
                    failed += receipt.id
                    log.warn(
                        "Contas: registro da intenção paga {} do pedido {} falhou: {}",
                        intent.id.value,
                        receipt.id.value,
                        e.javaClass.name,
                    )
                }
            }
        } while (page.size == PAGE_SIZE)
        if (settled > 0) log.info("Contas: {} intenção(ões) paga(s) sem pagamento registrada(s) na conta", settled)
        alert(refusals, failed)
        return settled
    }

    private fun paidBefore(
        succeededAt: Instant?,
        cutoff: Instant,
    ) = succeededAt != null && succeededAt <= cutoff

    /**
     * Aponta as recusas ainda não alertadas neste processo; esquece as que deixaram de ser recusa, mas não as que só
     * falharam nesta rodada ([failed]: corrida, deadlock), para não alertar de novo a mesma recusa.
     */
    @Suppress("TooGenericExceptionCaught") // o alerta nunca pode derrubar a busca
    private fun alert(
        refusals: Map<ReceiptRequestId, ReceiptRecovery>,
        failed: Set<ReceiptRequestId>,
    ) {
        alerted.retainAll(refusals.keys + failed)
        val fresh = refusals.filterKeys { it !in alerted }
        if (fresh.isEmpty()) return
        fresh.forEach { (id, outcome) ->
            log.warn("Contas: pedido de recebimento {} com a intenção paga não registrado: {}", id.value, outcome)
        }
        val counts =
            fresh.values
                .groupingBy { it.name }
                .eachCount()
                .toSortedMap()
        val text =
            "${fresh.size} pedido(s) de recebimento com o pagamento confirmado pelo provedor não puderam ser " +
                "registrados na conta (" + counts.entries.joinToString { "${it.key}: ${it.value}" } + ")."
        try {
            alertTransaction.executeWithoutResult {
                notifications.notify(
                    NotificationsTypes.INTEGRATION_FAILURE,
                    TITLE,
                    text,
                    NotificationRecipients.withPermission(BillingPermissions.SHIFTS_REVIEW),
                )
            }
            alerted += fresh.keys
        } catch (e: Exception) {
            log.warn("Contas: alerta dos pagamentos não registrados não enviado: {}", e.javaClass.name)
        }
    }

    private companion object {
        const val PAGE_SIZE = 200
        const val TITLE = "Pagamento confirmado fora da conta"
        val log: Logger = LoggerFactory.getLogger(ReceiptRecoveries::class.java)
    }
}
