package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.RefundChecks
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * A verificação das devoluções pela consulta ao provedor (D5 da E16 do M7), a cada
 * `zeny.payments.refunds.checks.interval` e sob a trava do ShedLock (`payments-refund-checks`). Não é `@Transactional`:
 * o [RefundChecks] recusa rodar dentro de uma transação. Não devolve nada: o ShedLock só trava método sem retorno.
 *
 * A trava dura até `PT30M`: até 50 devoluções (`batch-size`), cada uma com uma consulta de até 25 s (connect 5 s + read
 * 20 s); a verificação é idempotente (o `apply` repetido não muda nada), então uma execução que passe da trava só
 * repete consultas.
 */
@Component
class RefundChecksJob(
    private val checks: RefundChecks,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${zeny.payments.refunds.checks.interval}",
        initialDelayString = "\${zeny.payments.refunds.checks.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT30M")
    fun run() {
        val run = checks.checkDue()
        if (run.checked > 0) {
            log.info(
                "Verificação das devoluções: {} verificadas, {} confirmadas, {} recusadas, {} sem resposta, " +
                    "{} com erro",
                run.checked,
                run.confirmed,
                run.failed,
                run.queryFailed,
                run.errors,
            )
        }
    }

    companion object {
        const val LOCK_NAME = "payments-refund-checks"
    }
}
