package com.zeny.hotel.endofday.application

import com.zeny.hotel.endofday.EndOfDayRealtime
import com.zeny.hotel.endofday.domain.EndOfDayIssue
import com.zeny.hotel.endofday.domain.EndOfDayRun
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.endofday.domain.EndOfDayRunStep
import com.zeny.hotel.endofday.domain.RunStatus
import com.zeny.hotel.endofday.domain.StepStart
import com.zeny.hotel.endofday.domain.StepStatus
import com.zeny.hotel.endofday.infrastructure.EndOfDayRunRepository
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.DomainException
import com.zeny.hotel.shared.RealtimeMessage
import com.zeny.hotel.shared.RealtimePublisher
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * As transições da execução do fechamento (M6 E10), cada uma na transação dela e auditada. Chamadas da thread do motor
 * (sem contexto de segurança), ficam na trilha com o ator sistema. Toda transição trava a execução
 * ([EndOfDayRunRepository.lockForUpdate]) antes de lê-la, então duas transições da mesma execução nunca se cruzam.
 * Qualquer exceção desfaz a transição, inclusive uma *checked* que o trabalho de uma etapa lance sem declarar: o
 * `@EnableTransactionManagement` do `shared` usa `rollbackOn = ALL_EXCEPTIONS` (ARCHITECTURE §5, item 6).
 */
@Component
class EndOfDayRunTransitions(
    private val runs: EndOfDayRunRepository,
    private val issues: EndOfDayIssues,
    private val registry: EndOfDayStepRegistry,
    private val audit: AuditContext,
    private val clock: Clock,
    private val realtime: RealtimePublisher,
) {
    /**
     * Reconcilia a execução com o [registry] e inicia a próxima etapa ([EndOfDayRun.beginNext]): abre uma pendência
     * [STEP_UNREGISTERED] por etapa pulada e devolve a etapa iniciada, com a tentativa, ou nulo quando a execução
     * terminou (`COMPLETED`, agora ou antes).
     */
    @Audited(EndOfDayAudit.BEGIN_STEP)
    @Transactional
    fun begin(runId: EndOfDayRunId): StepStart? {
        val run = locked(runId)
        if (run.status == RunStatus.COMPLETED) {
            audit.noChanges()
            return null
        }
        audit.track(EndOfDayAudit.RUN, run.id) { run.auditState() }
        val now = now()
        val result = run.beginNext(registry.slots, now)
        result.skipped.forEach { open(run, it, STEP_UNREGISTERED, it, UNREGISTERED_MESSAGE) }
        publish(run)
        return result.started
    }

    /**
     * Roda o [work] da etapa [stepName] e a conclui com o resultado dele, na mesma transação. Antes, confere que a
     * etapa ainda está `RUNNING` com a mesma tentativa ([attempts]); se não está (outro executor passou à frente depois
     * de uma trava vencida), devolve `false` sem chamar o [work] e sem efeito. Uma exceção do [work] escapa e desfaz
     * tudo, inclusive as pendências levantadas por ele. Os avisos delas saem agrupados por tipo
     * ([EndOfDayIssues.notifyGrouped]), depois do [work], na mesma transação.
     *
     * A primeira instrução da transação troca o `idle_in_transaction_session_timeout` dela por
     * [STEP_IDLE_IN_TRANSACTION_TIMEOUT] (o `SET LOCAL`, feito por `set_config(…, true)`, desfeito no commit ou no
     * rollback).
     */
    @Audited(EndOfDayAudit.COMPLETE_STEP)
    @Transactional
    fun complete(
        runId: EndOfDayRunId,
        stepName: String,
        attempts: Int,
        work: (EndOfDayStepContext) -> EndOfDayStepOutcome,
    ): Boolean {
        runs.limitIdleInTransaction(STEP_IDLE_IN_TRANSACTION_TIMEOUT)
        val run = locked(runId)
        val step = run.steps.firstOrNull { it.name == stepName }
        if (run.status != RunStatus.RUNNING || step?.status != StepStatus.RUNNING || step.attempts != attempts) {
            audit.noChanges()
            return false
        }
        audit.track(EndOfDayAudit.RUN, run.id) { run.auditState() }
        val raised = mutableListOf<Pair<String, String?>>()
        val sink =
            EndOfDayIssueSink {
                kind,
                reference,
                message,
                ->
                issues.record(run.id, stepName, kind, reference, message)
                raised += kind to reference
            }
        val outcome = work(EndOfDayStepContext(run.id, run.businessDate, sink))
        issues.notifyGrouped(run.businessDate, raised)
        run.completeStep(stepName, outcome.result, now())
        publish(run)
        return true
    }

    /**
     * A tentativa [attempts] da etapa [stepName] falhou pelo [reason] (um código: veja [reasonOf]): etapa e execução
     * `FAILED` e uma pendência [STEP_FAILED] com a referência na etapa e o código como mensagem; devolve `true`. Um
     * [reason] longo é cortado no tamanho do resultado da etapa, para a falha nunca falhar por causa dele.
     *
     * Se a etapa está `RUNNING` noutra tentativa (outro executor a reiniciou depois de uma trava vencida), devolve
     * `false` sem efeito nem pendência: a falha é de uma tentativa que já não vale. Se a etapa já não está `RUNNING`
     * (concluída ou falhada por outro executor, por exemplo) ou a execução saiu de `RUNNING`, lança
     * [StepAttemptLostException]: a corrida perdida, que o motor trata como a de cima. Etapa desconhecida e execução
     * inexistente são recusadas com outra exceção, que não é corrida. Em toda recusa a transação é desfeita sem efeito.
     */
    @Audited(EndOfDayAudit.FAIL_STEP)
    @Transactional
    fun fail(
        runId: EndOfDayRunId,
        stepName: String,
        attempts: Int,
        reason: String,
    ): Boolean {
        val run = locked(runId)
        val step = run.steps.firstOrNull { it.name == stepName }
        if (step != null) {
            if (run.status != RunStatus.RUNNING || step.status != StepStatus.RUNNING) {
                throw StepAttemptLostException(stepName)
            }
            if (step.attempts != attempts) {
                audit.noChanges()
                return false
            }
        }
        audit.track(EndOfDayAudit.RUN, run.id) { run.auditState() }
        val now = now()
        val code = reason.take(EndOfDayRunStep.RESULT_LENGTH)
        run.failStep(stepName, code, now)
        open(run, stepName, STEP_FAILED, stepName, code)
        publish(run)
        return true
    }

    private fun locked(runId: EndOfDayRunId): EndOfDayRun =
        checkNotNull(runs.lockForUpdate(runId)) { "Execução do fechamento inexistente: ${runId.value}." }

    private fun publish(run: EndOfDayRun) = publishRunChanged(runs, realtime, run)

    @Suppress("LongParameterList") // os campos da pendência
    private fun open(
        run: EndOfDayRun,
        stepName: String,
        kind: String,
        reference: String,
        message: String,
    ) {
        val issue = issues.raise(run.id, run.businessDate, stepName, kind, reference, message)
        audit.created(EndOfDayAudit.RUN_ISSUE, issue.id) { issue.auditState() }
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    companion object {
        /** A pendência de uma etapa que falhou: referência = a etapa, mensagem = o código da falha. */
        const val STEP_FAILED = "STEP_FAILED"

        /** A pendência de uma etapa pulada por ter saído do registro: referência = a etapa. */
        const val STEP_UNREGISTERED = "STEP_UNREGISTERED"

        private const val UNREGISTERED_MESSAGE = "A etapa não está registrada nesta versão do servidor e foi pulada."

        /**
         * O `idle_in_transaction_session_timeout` da transação de uma etapa (M8 E20), no lugar dos 60 s da sessão
         * (`options` do pool, M8 E11). Enquanto o trabalho por item roda em `REQUIRES_NEW` (outra conexão), a
         * transação da etapa fica ociosa; com os 60 s, uma etapa com itens somando mais que isso tinha a sessão
         * encerrada pelo servidor e falhava. 30 min fica muito acima de uma etapa real (segundos a poucos minutos com
         * 30 UHs) e ainda é finito: derruba uma transação presa (parada em I/O externo, como o arquivo no S3),
         * soltando a trava `FOR NO KEY UPDATE` de `endofday.run` e o horizonte do snapshot, o que o ShedLock com
         * *keep-alive* não faz. Custo aceito: a transação tem xid desde o `FOR NO KEY UPDATE` de `endofday.run`, então
         * segura o download offline de todas as fontes (cursor, ARCHITECTURE §9) enquanto dura, até este teto. Não
         * `0`: o download offline e o vacuum ficariam parados sem limite até reiniciar a `api`. O `lock_timeout` de
         * 10 s da sessão continua valendo.
         */
        const val STEP_IDLE_IN_TRANSACTION_TIMEOUT = "30min"

        /**
         * O motivo gravado de uma falha: o `ErrorCode` de uma [DomainException], senão o nome simples da classe da
         * exceção. **Nunca** a mensagem, que pode ter dado pessoal.
         */
        fun reasonOf(error: Throwable): String =
            if (error is DomainException) {
                error.code.value
            } else {
                error.javaClass.simpleName.ifEmpty { error.javaClass.name.substringAfterLast('.') }
            }
    }
}

/**
 * A etapa [stepName] já não está na tentativa de quem quis falhá-la: outro executor a concluiu ou falhou (ou a
 * execução saiu de `RUNNING`) depois de uma trava vencida. Lançada só por [EndOfDayRunTransitions.fail]; o motor a
 * trata como corrida perdida. Qualquer outra `IllegalStateException` do `fail` é erro e escapa.
 */
internal class StepAttemptLostException(
    stepName: String,
) : IllegalStateException("A etapa $stepName já não está na tentativa deste executor.")

/**
 * Avisa o tópico `end-of-day` de que a execução mudou. Grava antes (`flush`): a versão otimista só sobe na gravação, e
 * a mensagem leva a versão que fica no banco. Só chame depois da última alteração da execução, dentro da transação.
 */
internal fun publishRunChanged(
    runs: EndOfDayRunRepository,
    realtime: RealtimePublisher,
    run: EndOfDayRun,
) {
    runs.flush()
    realtime.publish(EndOfDayRealtime.TOPIC, RealtimeMessage(EndOfDayRealtime.RUN, run.id.value, run.version))
}

/** Os códigos de auditoria do fechamento. */
internal object EndOfDayAudit {
    const val RUN = "endofday.run"
    const val RUN_ISSUE = "endofday.run-issue"
    const val BEGIN_STEP = "endofday.run-step.begin"
    const val COMPLETE_STEP = "endofday.run-step.complete"
    const val FAIL_STEP = "endofday.run-step.fail"
}

/** O retrato da execução para a trilha: situação e etapas (resultados são códigos). */
internal data class EndOfDayRunAuditState(
    val id: String,
    val businessDate: String,
    val status: String,
    val steps: List<EndOfDayRunStepAuditState>,
)

internal data class EndOfDayRunStepAuditState(
    val name: String,
    val status: String,
    val attempts: Int,
    val result: String?,
)

internal fun EndOfDayRun.auditState() =
    EndOfDayRunAuditState(
        id.value.toString(),
        businessDate.toString(),
        status.name,
        steps.map { EndOfDayRunStepAuditState(it.name, it.status.name, it.attempts, it.result) },
    )

/** O retrato da pendência para a trilha: sem a mensagem (fica só na API, para quem tem a permissão). */
internal data class EndOfDayIssueAuditState(
    val id: String,
    val runId: String,
    val stepName: String?,
    val kind: String,
    val reference: String?,
)

internal fun EndOfDayIssue.auditState() =
    EndOfDayIssueAuditState(id.toString(), runId.value.toString(), stepName, kind, reference)
