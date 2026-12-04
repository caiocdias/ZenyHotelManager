package com.zeny.hotel.billing.infrastructure

import com.zeny.hotel.billing.application.ReceiptRecoveries
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * A busca das intenções pagas sem pagamento na conta (M7 E34), a cada `zeny.billing.receipt-recovery.interval`
 * (padrão 15 min) e sob trava do ShedLock (`billing-receipt-recovery`): registra pelo caminho do `PaymentSucceeded` o
 * pedido de recebimento que ainda aguarda o pagamento com a intenção já `SUCCEEDED` e aponta as recusas
 * ([ReceiptRecoveries]). Não é `@Transactional` (uma transação por intenção) nem chama provedor externo. Não devolve
 * nada: o ShedLock só trava método sem retorno.
 */
@Component
class ReceiptRecoveryJob(
    private val recoveries: ReceiptRecoveries,
) {
    @Scheduled(
        fixedDelayString = "\${zeny.billing.receipt-recovery.interval}",
        initialDelayString = "\${zeny.billing.receipt-recovery.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT30M")
    fun run() {
        recoveries.run()
    }

    companion object {
        const val LOCK_NAME = "billing-receipt-recovery"
    }
}
