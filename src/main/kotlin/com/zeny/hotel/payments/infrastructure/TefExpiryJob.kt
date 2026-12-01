package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.shared.ExceptionClasses
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A expiração das intenções TEF pela validade (D3 da E03 do M7), a cada `zeny.payments.tef.expiry.interval` e sob a
 * trava do ShedLock (`payments-tef-expiry`). O TEF não tem provedor a consultar: a intenção `PENDING` do provedor `TEF`
 * com a validade passada vence por [PaymentIntentService.expire] com [ExpiryProof.ValidityPassed], que trava a
 * intenção (a mesma trava do reporte do terminal) e confere de novo, então uma intenção paga entre a seleção e a
 * expiração não vence. O aprovado que chega depois vira divergência, nunca um pagamento. A mesma rodada vence a
 * pré-autorização `PENDING` de janela do reporte passada ([PaymentIntentService.expireCardAuthorization], E19 do M7)
 * e a
 * devolução de estorno TEF `REQUESTED` de prazo do reporte passado ([PaymentIntentService.expireTefRefund], E25 do M7).
 *
 * Até `zeny.payments.tef.expiry.batch-size` intenções por rodada, as mais vencidas primeiro; cada uma é isolada: uma
 * exceção vai ao log só com as classes (nunca a mensagem) e não para as outras. Não é `@Transactional` (cada expiração
 * tem a sua transação) e não devolve nada: o ShedLock só trava método sem retorno. A trava dura até `PT10M`: a rodada
 * é só banco, e a expiração é idempotente.
 */
@Component
class TefExpiryJob(
    private val intents: PaymentIntentStore,
    private val expirations: PaymentIntentService,
    private val properties: PaymentsProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val reads = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    @Scheduled(
        fixedDelayString = "\${zeny.payments.tef.expiry.interval}",
        initialDelayString = "\${zeny.payments.tef.expiry.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT10M")
    fun run() {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val due = reads.execute { intents.overdueTefIntents(now, properties.tef.expiry.batchSize) }
        var expired = 0
        var errors = 0
        due.forEach { id ->
            try {
                if (expirations.expire(id, ExpiryProof.ValidityPassed)) expired++
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                errors++
                // Só as classes: a mensagem pode trazer dado do banco.
                log.warn("Expiração da intenção TEF {} falhou: {}", id.value, ExceptionClasses.chain(e))
            }
        }
        if (due.isNotEmpty()) {
            log.info("Expiração das intenções TEF: {} vencidas, {} com erro", expired, errors)
        }
        expireAuthorizations(now)
        expireRefunds(now)
    }

    /** As pré-autorizações `PENDING` de janela do reporte vencida (E19 do M7), na mesma rodada e com o mesmo lote. */
    private fun expireAuthorizations(now: Instant) {
        val due = reads.execute { expirations.overdueCardAuthorizations(now, properties.tef.expiry.batchSize) }
        var expired = 0
        var errors = 0
        due.forEach { id ->
            try {
                if (expirations.expireCardAuthorization(id)) expired++
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                errors++
                log.warn("Expiração da pré-autorização TEF {} falhou: {}", id.value, ExceptionClasses.chain(e))
            }
        }
        if (due.isNotEmpty()) {
            log.info("Expiração das pré-autorizações TEF: {} vencidas, {} com erro", expired, errors)
        }
    }

    /** As devoluções de estorno TEF `REQUESTED` de prazo do reporte vencido (E25 do M7), na mesma rodada e lote. */
    private fun expireRefunds(now: Instant) {
        val due = reads.execute { expirations.overdueTefRefunds(now, properties.tef.expiry.batchSize) }
        var expired = 0
        var errors = 0
        due.forEach { id ->
            try {
                if (expirations.expireTefRefund(id)) expired++
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                errors++
                log.warn("Vencimento do estorno TEF {} falhou: {}", id, ExceptionClasses.chain(e))
            }
        }
        if (due.isNotEmpty()) {
            log.info("Vencimento dos estornos TEF: {} vencidos, {} com erro", expired, errors)
        }
    }

    companion object {
        const val LOCK_NAME = "payments-tef-expiry"
    }
}
