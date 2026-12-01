package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckRun
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.shared.ExceptionClasses
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * A verificação das operações de terminal Smart POS pela consulta ao provedor (D8 da E18 do M7) e, a seguir, das
 * pré-autorizações Smart POS (D8 e D10 da E23 do M7), a cada
 * `zeny.payments.smart-pos.checks.interval` e sob a trava do ShedLock (`payments-terminal-checks`): o polling (o modo
 * sem webhook, RNF-02), a expiração com prova e o aprovado tardio de uma intenção vencida. Não é `@Transactional`: o
 * [TerminalOperationChecks] recusa rodar dentro de uma transação. Não devolve nada: o ShedLock só trava método sem
 * retorno.
 *
 * A trava dura até `PT10M`. Uma rodada de até 50 operações (`batch-size`) com consultas lentas pode passar disso, e
 * outra instância pode então rodar junto: a verificação é idempotente (a venda é uma por pagamento do adquirente, sob a
 * trava da intenção; a expiração e a falha só mudam a intenção ainda pendente), então o custo é repetir consultas.
 */
@Component
class TerminalChecksJob(
    private val checks: TerminalOperationChecks,
    private val authorizationChecks: TerminalAuthorizationChecks,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${zeny.payments.smart-pos.checks.interval}",
        initialDelayString = "\${zeny.payments.smart-pos.checks.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT10M")
    fun run() {
        // Cada passagem é isolada: a exceção de uma não impede a outra.
        val run =
            isolated("das operações") { checks.checkDue() } +
                isolated("das pré-autorizações") { authorizationChecks.checkDue() }
        if (run.checked > 0) {
            log.info(
                "Verificação das operações de terminal: {} verificadas, {} confirmadas, {} vencidas, {} seguras, " +
                    "{} sem resposta, {} com erro",
                run.checked,
                run.confirmed,
                run.expired,
                run.held,
                run.queryFailed,
                run.errors,
            )
        }
    }

    @Suppress("TooGenericExceptionCaught") // a falha de uma passagem só vai ao log, com as classes
    private fun isolated(
        what: String,
        pass: () -> TerminalCheckRun,
    ): TerminalCheckRun =
        try {
            pass()
        } catch (e: RuntimeException) {
            log.warn("Verificação {} de terminal falhou: {}", what, ExceptionClasses.chain(e))
            TerminalCheckRun(errors = 1)
        }

    companion object {
        const val LOCK_NAME = "payments-terminal-checks"
    }
}
