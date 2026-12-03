package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.ReconciliationRuns
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * O job diário opcional da conciliação (D10 da E05 do M7): um gatilho a cada
 * `zeny.payments.reconciliation.daily.interval` (15 min) sob a trava do ShedLock (`payments-reconciliation-daily`).
 * Com `daily.enabled=false` (o padrão) não faz nada; ligado, depois da hora local `daily.time`, concilia o dia
 * anterior de cada provedor com fonte e conexão e recupera as datas puladas (até 7 por rodada), e alerta quem tem
 * `payments.reconciliation.manage` (ver [ReconciliationRuns]).
 * Não é `@Transactional`: a leitura da porta roda fora de transação. Não devolve nada: o ShedLock só trava método sem
 * retorno.
 *
 * A trava dura até `PT30M`: até 7 datas por provedor, cada uma com a leitura da porta (prazo total `read-deadline`, até
 * 5 min); a execução repetida de uma data só grava outra execução (sem efeito financeiro), então uma execução que passe
 * da trava é segura.
 */
@Component
class ReconciliationJob(
    private val runs: ReconciliationRuns,
) {
    @Scheduled(
        fixedDelayString = "\${zeny.payments.reconciliation.daily.interval}",
        initialDelayString = "\${zeny.payments.reconciliation.daily.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT30M")
    fun run() {
        runs.runDaily()
    }

    companion object {
        const val LOCK_NAME = "payments-reconciliation-daily"
    }
}
