package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.PixChargeChecks
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * A verificação das cobranças Pix pela consulta ao provedor (D6 da E02 do M7), a cada
 * `zeny.payments.pix.checks.interval` e sob a trava do ShedLock (`payments-pix-checks`): o polling (o modo de
 * produção sem webhook, RNF-02), o fallback dos avisos do webhook que não couberam no executor e a expiração com
 * prova.
 * Não é `@Transactional`: o [PixChargeChecks] recusa rodar dentro de uma transação. Não devolve nada: o ShedLock só
 * trava método sem retorno.
 *
 * A trava dura até `PT30M`: até 50 cobranças (`batch-size`), cada uma com uma consulta de até 25 s (connect 5 s +
 * read 20 s); a verificação é idempotente (a confirmação pelo `endToEndId`, a expiração condicionada a ainda
 * pendente), então uma execução que passe da trava só repete consultas. O custo é uma instância que morre com a trava
 * presa atrasar a verificação por até 30 min, o mesmo teto da cadência.
 */
@Component
class PixChecksJob(
    private val checks: PixChargeChecks,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${zeny.payments.pix.checks.interval}",
        initialDelayString = "\${zeny.payments.pix.checks.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT30M")
    fun run() {
        val run = checks.checkDue()
        if (run.checked > 0) {
            log.info(
                "Verificação das cobranças Pix: {} verificadas, {} confirmadas, {} vencidas, {} sem resposta, " +
                    "{} com erro",
                run.checked,
                run.confirmed,
                run.expired,
                run.queryFailed,
                run.errors,
            )
        }
    }

    companion object {
        const val LOCK_NAME = "payments-pix-checks"
    }
}
