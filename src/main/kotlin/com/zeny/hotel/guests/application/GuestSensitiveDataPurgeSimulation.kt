package com.zeny.hotel.guests.application

import com.zeny.hotel.guests.GuestsPermissions
import com.zeny.hotel.shared.AuditOutcome
import com.zeny.hotel.shared.AuditRecord
import com.zeny.hotel.shared.AuditTrail
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.CurrentActor
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration

/** A simulação do expurgo e a configuração com que ela foi feita (sem dado de hóspede). */
data class SensitiveDataPurgeSimulation(
    val result: SensitiveDataPurgeResult,
    val configuredMode: SensitiveDataPurgeMode,
    val retention: Duration,
    val fnrhHoldCap: Duration,
)

/**
 * A simulação do expurgo dos dados sensíveis da FNRH pedida pela API (M8 E16, D-E16-8): roda o
 * [GuestSensitiveDataPurgeService] em [SensitiveDataPurgeMode.SIMULATE] (não trava nem escreve em nenhum perfil e não
 * alimenta as métricas do job) e grava **uma entrada na trilha** com o usuário, o modo e as contagens, sem id nem dado
 * de hóspede. Exige `guests.sensitiveDataPurge.simulate`.
 */
@Service
@Suppress("LongParameterList") // as portas da simulação: serviço, configuração, autorização, ator, trilha e relógio
class GuestSensitiveDataPurgeSimulationService(
    private val service: GuestSensitiveDataPurgeService,
    private val properties: GuestSensitiveDataPurgeProperties,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditTrail,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    fun simulate(): SensitiveDataPurgeSimulation {
        authorization.require(GuestsPermissions.SENSITIVE_DATA_PURGE_SIMULATE)
        val actor = currentActor.current()
        val result = service.run(SensitiveDataPurgeMode.SIMULATE)
        transactions.executeWithoutResult {
            audit.append(
                listOf(
                    AuditRecord(
                        occurredAt = clock.instant(),
                        action = GuestsAudit.SENSITIVE_DATA_PURGE_SIMULATE,
                        outcome = AuditOutcome.SUCCEEDED,
                        errorCode = null,
                        userId = actor.userId,
                        deviceSessionId = actor.deviceSessionId,
                        entityType = null,
                        entityId = null,
                        before = null,
                        after = result.auditState(),
                        approvalId = null,
                    ),
                ),
            )
        }
        return SensitiveDataPurgeSimulation(result, properties.mode, properties.retention, properties.fnrhHoldCap)
    }
}
