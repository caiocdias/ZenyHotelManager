package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.PaymentRequestSender
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * O envio dos pedidos ao provedor de pagamento (M7 E14, D8), a cada `zeny.payments.requests.interval` e sob a trava do
 * ShedLock (`payments-requests-send`). Não é `@Transactional`: o [PaymentRequestSender] recusa rodar dentro de uma
 * transação. Sem provedor configurado, não faz nada. Não devolve nada: o ShedLock só trava método sem retorno.
 *
 * A trava dura até `PT1H` pelo mesmo motivo do envio à FNRH: até 50 pedidos (`batch-size`), cada um com até duas
 * chamadas ao provedor de até 25 s (connect 5 s + read 20 s); uma trava curta expiraria no meio da execução. A tomada
 * de cada pedido tem prazo próprio, então outra instância nunca repete uma escrita no ar. O custo é uma instância que
 * morre com a trava presa atrasar o envio por até 1 h, o mesmo teto do backoff.
 */
@Component
class PaymentRequestJob(
    private val sender: PaymentRequestSender,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${zeny.payments.requests.interval}",
        initialDelayString = "\${zeny.payments.requests.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT1H")
    fun send() {
        val run = sender.sendDue()
        if (run.sent + run.retrying + run.failed > 0) {
            log.info(
                "Envio ao provedor de pagamento: {} enviados, {} adiados, {} com falha, {} pulados",
                run.sent,
                run.retrying,
                run.failed,
                run.skipped,
            )
        }
    }

    companion object {
        const val LOCK_NAME = "payments-requests-send"
    }
}
