package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import com.zeny.hotel.shared.UuidV7
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** A tabela de onde vem uma divergência gravada (E31 do M7). */
enum class RecordedDiscrepancySource {
    /** `payments.confirmation_discrepancy`: uma observação do provedor que não casou com a intenção (E01 em diante). */
    CONFIRMATION,

    /** `payments.card_authorization_report` com `outcome = DISCREPANCY` (pré-autorização ou liberação; E19, E23). */
    CARD_AUTHORIZATION_REPORT,

    /** `payments.tef_refund_report` com `outcome = DISCREPANCY` (estorno TEF; E25). */
    TEF_REFUND_REPORT,
}

/** O item da conciliação que cobre a divergência: o da execução mais recente que a achou. */
data class RecordedDiscrepancyLink(
    val runId: UUID,
    val itemId: UUID,
    val result: ReconciliationResult,
    val executedAt: Instant,
)

/** A ciência com motivo de uma divergência gravada, com o item da conciliação que a cobria. */
data class RecordedDiscrepancyResolutionView(
    val id: UUID,
    val reconciliationItemId: UUID,
    val reason: String,
    val resolvedBy: UUID,
    val resolvedAt: Instant,
)

/**
 * Uma divergência gravada, de qualquer das três [RecordedDiscrepancySource]. [kind] é o tipo da
 * `confirmation_discrepancy` ou o tipo do reporte (`PRE_AUTHORIZATION`, `RELEASE`, `REFUND`); [amount] e [observedAt]
 * são o valor e o instante observados. Os ids nulos são os que a fonte não tem. Sem referência do provedor nem dado de
 * cartão (RNF-10): o operador abre a intenção, a venda ou o item da conciliação pelo id.
 */
data class RecordedDiscrepancyView(
    val source: RecordedDiscrepancySource,
    val id: UUID,
    val kind: String,
    val intentId: UUID?,
    val refundId: UUID?,
    val cardTransactionId: UUID?,
    val cardAuthorizationId: UUID?,
    val amount: Money,
    val observedAt: Instant,
    val reconciliation: RecordedDiscrepancyLink?,
    val resolution: RecordedDiscrepancyResolutionView?,
)

/** As divergências gravadas e a resolução delas por SQL, na transação corrente. */
interface RecordedDiscrepancyStore {
    /** As divergências com id menor que [after], da mais nova à mais antiga, filtradas por [resolved] se dado. */
    fun list(
        resolved: Boolean?,
        after: UUID?,
        limit: Int,
    ): List<RecordedDiscrepancyView>

    fun find(
        source: RecordedDiscrepancySource,
        id: UUID,
    ): RecordedDiscrepancyView?

    /** Grava a resolução; o índice único recusa a segunda ([DuplicateKeyException]). */
    fun addResolution(
        source: RecordedDiscrepancySource,
        discrepancyId: UUID,
        resolution: RecordedDiscrepancyResolutionView,
    )
}

/**
 * As divergências gravadas desde a E01 (E31 do M7, H27): a lista e a leitura com o item da conciliação que as
 * cobre, e a resolução, que é ciência com motivo, auditada, numa linha nova (RN-03): não altera a divergência, a
 * intenção, a venda nem a devolução. Só resolve a divergência que uma execução da conciliação já cobriu (`422`
 * sem ela) e uma vez só (`409`, inclusive na corrida). Tudo exige `payments.reconciliation.manage`.
 */
@Service
class RecordedDiscrepancies(
    private val store: RecordedDiscrepancyStore,
    private val authorization: Authorization,
    private val actor: CurrentActor,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun list(
        resolved: Boolean?,
        page: PageParams,
    ): CursorPage<RecordedDiscrepancyView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        return CursorPage.fromRows(store.list(resolved, after, page.limit + 1), page.limit) {
            PageCursor.of(it.id.toString())
        }
    }

    @Transactional(readOnly = true)
    fun get(
        source: RecordedDiscrepancySource,
        id: UUID,
    ): RecordedDiscrepancyView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        return store.find(source, id) ?: throw notFound()
    }

    /**
     * Resolve a divergência com o [reason]: grava a resolução ligada ao item da conciliação que a cobre. `404` se não
     * existe, `422 RECORDED_DISCREPANCY_NOT_RECONCILED` sem item, `409` se já resolvida.
     */
    @Audited(PaymentsAudit.RESOLVE_RECORDED_DISCREPANCY)
    @Transactional
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    fun resolve(
        source: RecordedDiscrepancySource,
        id: UUID,
        reason: String,
    ): RecordedDiscrepancyView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val text = reason.trim()
        if (text.length !in MIN_REASON..MAX_REASON) {
            throw InvalidInputException(
                ErrorCodes.VALIDATION_FAILED,
                "O motivo vai de $MIN_REASON a $MAX_REASON caracteres.",
                listOf(FieldViolation("reason", "SIZE", "O motivo vai de $MIN_REASON a $MAX_REASON caracteres.")),
            )
        }
        val discrepancy = store.find(source, id) ?: throw notFound()
        if (discrepancy.resolution != null) throw alreadyResolved()
        val link =
            discrepancy.reconciliation ?: throw BusinessRuleException(
                PaymentsErrorCodes.RECORDED_DISCREPANCY_NOT_RECONCILED,
                "Nenhuma execução da conciliação cobriu esta divergência: concilie o período antes de resolvê-la.",
            )
        val resolution =
            RecordedDiscrepancyResolutionView(
                UuidV7.generate(),
                link.itemId,
                text,
                actor.current().userId.value,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        try {
            store.addResolution(source, id, resolution)
        } catch (e: DuplicateKeyException) {
            throw alreadyResolved().also { it.addSuppressed(e) }
        }
        // O motivo vai à trilha (sem número de cartão: o DTO o recusa); só ids, nenhuma referência do provedor.
        audit.created(PaymentsAudit.RECORDED_DISCREPANCY_RESOLUTION, resolution.id) {
            mapOf(
                "source" to source.name,
                "discrepancyId" to id.toString(),
                "kind" to discrepancy.kind,
                "reconciliationItemId" to link.itemId.toString(),
                "reason" to text,
            )
        }
        return discrepancy.copy(resolution = resolution)
    }

    private fun notFound() =
        NotFoundException(PaymentsErrorCodes.RECORDED_DISCREPANCY_NOT_FOUND, "A divergência gravada não existe.")

    private fun alreadyResolved() =
        ConflictException(
            PaymentsErrorCodes.RECORDED_DISCREPANCY_ALREADY_RESOLVED,
            "A divergência gravada já foi resolvida.",
        )

    private companion object {
        const val MIN_REASON = 3
        const val MAX_REASON = 500
    }
}
