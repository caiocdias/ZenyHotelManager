package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.CardTokens
import com.zeny.hotel.shared.ExceptionClasses
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * O expurgo dos tokens de cartão pela retenção (D3 da E20 do M7; LGPD), a cada
 * `zeny.payments.card-tokens.purge.interval` e sob a trava do ShedLock (`payments-card-token-purge`): o token `ACTIVE`
 * que passou do teto (o fim da validade do cartão, no fuso do hotel, mais `zeny.payments.card-tokens.retention`) ou do
 * prazo pelo fim do dono (`purge_after`, gravado pela retenção pela finalidade) vira `PURGED` por [CardTokens.purge],
 * que trava a linha (a mesma trava da remoção pelo operador) e confere de novo, então o token removido entre a seleção
 * e o expurgo não muda nem vai à trilha outra vez.
 *
 * Até `zeny.payments.card-tokens.purge.batch-size` tokens por rodada, os de validade mais antiga primeiro; cada um é
 * isolado: uma exceção vai ao log só com as classes (nunca a mensagem) e não para os outros. Não é `@Transactional`
 * (cada expurgo tem a sua transação) e não devolve nada: o ShedLock só trava método sem retorno. A trava dura até
 * `PT10M`: a rodada é só banco, e o expurgo é idempotente.
 */
@Component
class CardTokenPurgeJob(
    private val tokens: CardTokens,
    private val properties: PaymentsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        fixedDelayString = "\${zeny.payments.card-tokens.purge.interval}",
        initialDelayString = "\${zeny.payments.card-tokens.purge.initial-delay}",
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT10M")
    fun run() {
        val due = tokens.dueForPurge(properties.cardTokens.purge.batchSize)
        var purged = 0
        var errors = 0
        due.forEach { id ->
            try {
                if (tokens.purge(id)) purged++
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                errors++
                // Só as classes: a mensagem pode trazer dado do banco.
                log.warn("Expurgo do token de cartão {} falhou: {}", id.value, ExceptionClasses.chain(e))
            }
        }
        if (due.isNotEmpty()) {
            log.info("Expurgo dos tokens de cartão: {} expurgados, {} com erro", purged, errors)
        }
    }

    companion object {
        const val LOCK_NAME = "payments-card-token-purge"
    }
}
