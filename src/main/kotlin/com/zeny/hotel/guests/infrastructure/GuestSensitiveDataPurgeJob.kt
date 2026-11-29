package com.zeny.hotel.guests.infrastructure

import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeProperties
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeService
import com.zeny.hotel.guests.application.GuestsAudit
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import com.zeny.hotel.guests.application.SensitiveDataPurgeResult
import com.zeny.hotel.guests.application.auditState
import com.zeny.hotel.shared.AuditOutcome
import com.zeny.hotel.shared.AuditRecord
import com.zeny.hotel.shared.AuditTrail
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/**
 * O expurgo periódico dos dados sensíveis da FNRH (M8 E16, Q-07): a cada `zeny.guests.sensitive-data-purge.interval`
 * (padrão 7 dias), sob a trava `guests-sensitive-data-purge` do ShedLock, roda o [GuestSensitiveDataPurgeService] no
 * modo configurado (`OFF` não faz nada) e grava **uma entrada na trilha por execução**
 * (`guests.sensitive-data-purge.run`, sem usuário: é o sistema), com o modo e as contagens, sem id nem dado de
 * hóspede.
 *
 * Métricas (só as execuções do job as alimentam, não a simulação da API; `NaN` antes da primeira, em qualquer
 * modo): `zeny.guests.sensitive-data.purge.held` com a tag `reason`
 * (`in_house`, `fnrh_blocking`, `fnrh_capped`: titulares vencidos que ficaram retidos) e
 * `zeny.guests.sensitive-data.purge.past-cap` (titulares expurgados depois do teto da retenção da FNRH),
 * `...purge.failed` (titulares que falharam na última execução) e `...purge.last-run` (instante, em segundos epoch,
 * da última execução concluída do job; em `OFF` fica `NaN`).
 */
@Component
class GuestSensitiveDataPurgeJob(
    private val service: GuestSensitiveDataPurgeService,
    private val properties: GuestSensitiveDataPurgeProperties,
    private val audit: AuditTrail,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) : MeterBinder {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    @Volatile
    private var last: SensitiveDataPurgeResult? = null

    /** O resultado da última execução **do job** (a simulação pela API não conta); `null` antes da primeira. */
    val lastResult: SensitiveDataPurgeResult? get() = last

    @Volatile
    private var lastRunAt: Instant? = null

    override fun bindTo(registry: MeterRegistry) {
        HELD_REASONS.forEach { (reason, count) ->
            Gauge
                .builder(
                    HELD_METRIC,
                    this,
                ) { job -> job.lastResult?.let { count(it).toDouble() } ?: Double.NaN }
                .tag("reason", reason)
                .description("Titulares com o prazo vencido que o expurgo dos dados sensíveis reteve, por motivo")
                .register(registry)
        }
        Gauge
            .builder(PAST_CAP_METRIC, this) { job ->
                job.lastResult
                    ?.purgedPastCap
                    ?.toDouble() ?: Double.NaN
            }.description("Titulares expurgados depois do teto da retenção da FNRH na última execução")
            .register(registry)
        Gauge
            .builder(FAILED_METRIC, this) { job ->
                job.lastResult
                    ?.failed
                    ?.toDouble() ?: Double.NaN
            }.description("Titulares cujo expurgo dos dados sensíveis falhou na última execução do job")
            .register(registry)
        Gauge
            .builder(LAST_RUN_METRIC, this) { job ->
                job.lastRunAt?.epochSecond?.toDouble() ?: Double.NaN
            }.description("Instante (segundos epoch) da última execução concluída do job de expurgo")
            .register(registry)
    }

    @Scheduled(
        fixedDelayString = "\${zeny.guests.sensitive-data-purge.interval}",
        initialDelayString = "\${zeny.guests.sensitive-data-purge.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT1H")
    fun run() {
        purgeNow()?.let {
            log.info(
                "Expurgo dos dados sensíveis ({}): {} expurgados, {} no prazo, {} retidos, {} com falha",
                it.mode,
                it.purged,
                it.notDue,
                it.heldInHouse + it.heldFnrhBlocking + it.heldFnrhCapped,
                it.failed,
            )
        }
    }

    /** Uma execução no modo configurado, com a entrada da trilha; `null` com o modo `OFF`. */
    fun purgeNow(): SensitiveDataPurgeResult? {
        if (properties.mode == SensitiveDataPurgeMode.OFF) return null
        val result = service.run(properties.mode)
        last = result
        lastRunAt = clock.instant()
        transactions.executeWithoutResult {
            audit.append(
                listOf(
                    AuditRecord(
                        occurredAt = clock.instant(),
                        action = GuestsAudit.SENSITIVE_DATA_PURGE_RUN,
                        outcome = AuditOutcome.SUCCEEDED,
                        errorCode = null,
                        userId = null,
                        deviceSessionId = null,
                        entityType = null,
                        entityId = null,
                        before = null,
                        after = result.auditState(),
                        approvalId = null,
                    ),
                ),
            )
        }
        return result
    }

    companion object {
        const val LOCK_NAME = "guests-sensitive-data-purge"
        const val HELD_METRIC = "zeny.guests.sensitive-data.purge.held"
        const val PAST_CAP_METRIC = "zeny.guests.sensitive-data.purge.past-cap"
        const val FAILED_METRIC = "zeny.guests.sensitive-data.purge.failed"
        const val LAST_RUN_METRIC = "zeny.guests.sensitive-data.purge.last-run"

        private val HELD_REASONS: List<Pair<String, (SensitiveDataPurgeResult) -> Int>> =
            listOf(
                "in_house" to { it.heldInHouse },
                "fnrh_blocking" to { it.heldFnrhBlocking },
                "fnrh_capped" to { it.heldFnrhCapped },
            )
    }
}
