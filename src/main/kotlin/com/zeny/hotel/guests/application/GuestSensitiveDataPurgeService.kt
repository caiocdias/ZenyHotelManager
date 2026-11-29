package com.zeny.hotel.guests.application

import com.zeny.hotel.guests.FnrhPurgeHold
import com.zeny.hotel.guests.GuestFnrhPurgeHold
import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.guests.GuestStayHistory
import com.zeny.hotel.guests.GuestStayStatus
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/**
 * O resultado de uma execução do expurgo, em contagens **por titular** (o perfil e os absorvidos). Em
 * [SensitiveDataPurgeMode.SIMULATE], [purged] é "seria expurgado". [purgedPastCap] também conta em [purged]. Nunca
 * leva id nem dado de hóspede.
 */
data class SensitiveDataPurgeResult(
    val mode: SensitiveDataPurgeMode,
    val asOf: Instant,
    val purged: Int,
    val notDue: Int,
    val heldInHouse: Int,
    val heldFnrhBlocking: Int,
    val heldFnrhCapped: Int,
    val purgedPastCap: Int,
    val failed: Int,
)

/** Um titular lido para o expurgo: os perfis dele e o instante de referência do dado sensível mais recente. */
class PurgeHolder(
    val guestIds: List<GuestId>,
    /** `sensitive_data_recorded_at` (ou `created_at`) mais recente entre os perfis com dado; `null`: nenhum tem. */
    val dataReference: Instant?,
)

/** O acesso do expurgo às linhas de `guests.guest` (JDBC: o expurgo nunca carrega a entidade nem decifra). */
interface GuestSensitiveDataPurgeStore {
    /** Os titulares ativos (nunca um absorvido) que têm dado sensível, neles ou na cadeia que absorveram. */
    fun holders(): List<GuestId>

    /**
     * O titular [holder] e a cadeia dele. [forUpdate]: trava as linhas (o titular e depois a cadeia, em ordem de id,
     * como a anonimização) e relê o estado dentro da trava. `null`: não é mais um titular ativo.
     */
    fun holder(
        holder: GuestId,
        forUpdate: Boolean,
    ): PurgeHolder?

    /** Apaga o dado sensível, a descrição do gênero e a referência dos perfis [guestIds], em [now]. */
    fun purge(
        guestIds: List<GuestId>,
        now: Instant,
    ): Int
}

/**
 * O expurgo dos dados sensíveis da FNRH (M8 E16, Q-07, RN-19): a raça/cor, a deficiência e a descrição do gênero de
 * um titular saem [GuestSensitiveDataPurgeProperties.retention] depois da referência (o mais recente entre o último
 * check-out e a gravação do dado), salvo estadia em curso e retenção da FNRH (D-E16-4, D-E16-5). Consumido pelo job e
 * pela simulação da API.
 *
 * Um titular por transação: as linhas ficam travadas e as portas e a referência são consultadas de novo dentro da
 * trava, de modo que um dado regravado depois do corte não é apagado. A [SensitiveDataPurgeMode.SIMULATE] não trava
 * nem escreve. Um titular que falha entra em `failed` (só a classe do erro vai ao log) e não interrompe os outros.
 */
@Service
class GuestSensitiveDataPurgeService(
    private val store: GuestSensitiveDataPurgeStore,
    private val properties: GuestSensitiveDataPurgeProperties,
    private val stays: ObjectProvider<GuestStayHistory>,
    private val fnrhHolds: ObjectProvider<GuestFnrhPurgeHold>,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transactions = TransactionTemplate(transactionManager)

    @Volatile
    private var last: SensitiveDataPurgeResult? = null

    /** O resultado da última execução, em qualquer modo e por qualquer chamador; `null` antes da primeira. */
    val lastResult: SensitiveDataPurgeResult? get() = last

    fun run(mode: SensitiveDataPurgeMode): SensitiveDataPurgeResult {
        val now = clock.instant()
        val totals = Totals()
        if (mode != SensitiveDataPurgeMode.OFF) {
            store.holders().forEach { holder ->
                val outcome =
                    runCatching { process(holder, mode, now) }
                        .onFailure { log.warn("Expurgo dos dados sensíveis falhou ({})", it.javaClass.simpleName) }
                        .getOrDefault(Outcome.FAILED)
                totals.count(outcome)
            }
        }
        return totals.result(mode, now).also { last = it }
    }

    private fun process(
        holder: GuestId,
        mode: SensitiveDataPurgeMode,
        now: Instant,
    ): Outcome =
        if (mode == SensitiveDataPurgeMode.PURGE) {
            checkNotNull(transactions.execute { decide(holder, true, now) })
        } else {
            decide(holder, false, now)
        }

    private fun decide(
        holderId: GuestId,
        forUpdate: Boolean,
        now: Instant,
    ): Outcome {
        val holder = store.holder(holderId, forUpdate)
        val dataReference = holder?.dataReference ?: return Outcome.SKIPPED
        val stay = stayOf(holder.guestIds, forUpdate)
        val due = listOfNotNull(stay.lastCheckOutAt, dataReference).max().plus(properties.retention)
        val hold = if (now < due) null else holdOf(holder.guestIds)
        val outcome =
            when {
                now < due -> Outcome.NOT_DUE
                stay.inHouse -> Outcome.HELD_IN_HOUSE
                hold == FnrhPurgeHold.BLOCKING -> Outcome.HELD_FNRH_BLOCKING
                hold == FnrhPurgeHold.CAPPED && now < due.plus(properties.fnrhHoldCap) -> Outcome.HELD_FNRH_CAPPED
                hold == FnrhPurgeHold.CAPPED -> Outcome.PURGED_PAST_CAP
                else -> Outcome.PURGED
            }
        if (forUpdate && outcome.purges) store.purge(holder.guestIds, now)
        return outcome
    }

    private fun stayOf(
        guestIds: List<GuestId>,
        forUpdate: Boolean,
    ): GuestStayStatus {
        val all = stays.orderedStream().map { it.stayStatus(guestIds, forUpdate) }.toList()
        return GuestStayStatus(all.any { it.inHouse }, all.mapNotNull { it.lastCheckOutAt }.maxOrNull())
    }

    private fun holdOf(guestIds: List<GuestId>): FnrhPurgeHold? {
        val all =
            fnrhHolds
                .orderedStream()
                .map { it.hold(guestIds) }
                .toList()
                .filterNotNull()
        return if (FnrhPurgeHold.BLOCKING in all) FnrhPurgeHold.BLOCKING else all.firstOrNull()
    }

    private enum class Outcome(
        val purges: Boolean = false,
    ) {
        SKIPPED,
        NOT_DUE,
        HELD_IN_HOUSE,
        HELD_FNRH_BLOCKING,
        HELD_FNRH_CAPPED,
        PURGED(purges = true),
        PURGED_PAST_CAP(purges = true),
        FAILED,
    }

    private class Totals {
        private val counts = Outcome.entries.associateWith { 0 }.toMutableMap()

        fun count(outcome: Outcome) {
            counts[outcome] = counts.getValue(outcome) + 1
        }

        fun result(
            mode: SensitiveDataPurgeMode,
            asOf: Instant,
        ): SensitiveDataPurgeResult {
            val pastCap = counts.getValue(Outcome.PURGED_PAST_CAP)
            return SensitiveDataPurgeResult(
                mode = mode,
                asOf = asOf,
                purged = counts.getValue(Outcome.PURGED) + pastCap,
                notDue = counts.getValue(Outcome.NOT_DUE),
                heldInHouse = counts.getValue(Outcome.HELD_IN_HOUSE),
                heldFnrhBlocking = counts.getValue(Outcome.HELD_FNRH_BLOCKING),
                heldFnrhCapped = counts.getValue(Outcome.HELD_FNRH_CAPPED),
                purgedPastCap = pastCap,
                failed = counts.getValue(Outcome.FAILED),
            )
        }
    }
}
