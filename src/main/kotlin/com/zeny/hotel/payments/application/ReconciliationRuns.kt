package com.zeny.hotel.payments.application

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BadGatewayException
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A leitura das transações no provedor falhou ou estourou o prazo (`502 RECONCILIATION_SOURCE_FAILED`). */
class ReconciliationSourceFailedException :
    BadGatewayException(
        PaymentsErrorCodes.RECONCILIATION_SOURCE_FAILED,
        "A leitura das transações no provedor falhou; nada foi gravado.",
    )

/**
 * A orquestração da conciliação (D9 e D10 da E05 do M7): lê a fonte das transações (a porta **fora de transação**, ou o
 * extrato CSV) e só então chama o [ReconciliationService] transacional; lista e lê as execuções e os itens; resolve uma
 * divergência (ciência com motivo, auditada, sem tocar em intenção, venda nem pagamento); e roda o job diário.
 *
 * Tudo, menos o job, exige `payments.reconciliation.manage`. Resolver o item `MATCHED` é `422`; resolver de novo uma
 * divergência (pelo item ou por outra execução que a achou de novo), inclusive na corrida, é `409`.
 *
 * O job ([runDaily]) não tem ator: executa com `executedBy` nulo. Para cada provedor com fonte e conexão, concilia as
 * datas de `[última data do job + 1, currentBusinessDate - 1]`, até [MAX_DATES_PER_ROUND] por rodada, da mais antiga; a
 * leitura que falha alerta (uma vez por provedor e data, por processo) e para o provedor naquela rodada, para a data
 * pulada não ser esquecida.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas da orquestração
class ReconciliationRuns(
    private val service: ReconciliationService,
    private val store: ReconciliationStore,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val parser: StatementCsvParser,
    private val hotel: HotelApi,
    private val authorization: Authorization,
    private val actor: CurrentActor,
    private val alerts: ReconciliationAlerts,
    private val audit: AuditContext,
    private val clock: Clock,
    private val properties: PaymentsProperties,
) {
    private val alertedFailures: MutableSet<Pair<PaymentProviderCode, LocalDate>> = ConcurrentHashMap.newKeySet()

    /** Concilia o [request] lendo as transações pela porta do provedor. */
    fun runFromProvider(request: ReconciliationRequest): ReconciliationRunView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        return fromProvider(request, actor.current().userId)
    }

    /** Exige a permissão da conciliação; o controller a chama antes de ler o corpo do extrato. */
    fun requireManage() {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
    }

    /** Concilia o [request] (com o `statementFormat`) sobre o extrato CSV [content]. */
    @Suppress("ThrowsCount") // cada recusa do extrato tem o seu motivo
    fun runFromStatement(
        request: ReconciliationRequest,
        content: ByteArray,
    ): ReconciliationRunView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val window = service.window(request)
        val name = requireNotNull(request.statementFormat) { "O extrato precisa do formato" }
        val format =
            properties.reconciliation.statementFormats[name]
                ?: throw statementInvalid(
                    null,
                    listOf(FieldViolation("format", "UNKNOWN", "Formato de extrato desconhecido.")),
                )
        if (request.provider !in providers.knownCodes && request.provider != PaymentProviderCode.TEF) {
            throw InvalidInputException(
                ErrorCodes.VALIDATION_FAILED,
                "Provedor desconhecido.",
                listOf(FieldViolation("provider", "UNKNOWN", "Provedor desconhecido.")),
            )
        }
        val parsed =
            try {
                parser.parse(format, content, window.zone, tef = request.provider == PaymentProviderCode.TEF)
            } catch (e: StatementInvalidException) {
                throw statementInvalid(
                    e,
                    e.problems.map {
                        FieldViolation(
                            if (it.line == 0) "statement" else "line.${it.line}",
                            it.reason.name,
                            "Linha recusada: ${it.reason.name}.",
                        )
                    },
                )
            }
        return service.reconcile(
            UuidV7.generate(),
            request,
            parsed,
            ReconciliationSource.STATEMENT,
            actor.current().userId,
        )
    }

    /** As execuções, da mais nova à mais antiga, por cursor. */
    fun list(page: PageParams): CursorPage<ReconciliationRunView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        return CursorPage.fromRows(store.runs(after, page.limit + 1), page.limit) { PageCursor.of(it.id.toString()) }
    }

    /** A execução [runId]; `404 RECONCILIATION_NOT_FOUND` se não existe. */
    fun get(runId: UUID): ReconciliationRunView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        return store.run(runId) ?: throw notFound()
    }

    /** Os itens divergentes da execução [runId], com a resolução, por cursor. */
    fun items(
        runId: UUID,
        page: PageParams,
    ): CursorPage<ReconciliationItemView> {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val after = page.decodedCursor()?.uuid(0)
        store.run(runId) ?: throw notFound()
        return CursorPage.fromRows(store.divergentItems(runId, after, page.limit + 1), page.limit) {
            PageCursor.of(it.id.toString())
        }
    }

    /**
     * Resolve a divergência do item [itemId] com o [reason] (ciência com motivo): grava só a resolução. `404` se o item
     * não existe, `422 RECONCILIATION_ITEM_NOT_DIVERGENT` se é `MATCHED`, `409` se a divergência já foi resolvida.
     */
    @Audited(PaymentsAudit.RESOLVE_RECONCILIATION)
    @Transactional
    @Suppress("ThrowsCount") // cada recusa tem o seu código
    fun resolve(
        itemId: UUID,
        reason: String,
    ): ReconciliationResolutionView {
        authorization.require(PaymentsPermissions.RECONCILIATION_MANAGE)
        val text = reason.trim()
        if (text.length !in MIN_REASON..MAX_REASON) {
            throw InvalidInputException(
                ErrorCodes.VALIDATION_FAILED,
                "O motivo vai de $MIN_REASON a $MAX_REASON caracteres.",
                listOf(FieldViolation("reason", "SIZE", "O motivo vai de $MIN_REASON a $MAX_REASON caracteres.")),
            )
        }
        val resolvedBy = actor.current().userId
        val item = store.item(itemId) ?: throw notFound()
        if (item.divergenceKey == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.RECONCILIATION_ITEM_NOT_DIVERGENT,
                "O item casou com a transação: não há divergência a resolver.",
            )
        }
        if (item.resolution != null) throw alreadyResolved()
        val resolution =
            try {
                store.addResolution(
                    UuidV7.generate(),
                    itemId,
                    text,
                    resolvedBy,
                    clock.instant().truncatedTo(ChronoUnit.MICROS),
                )
            } catch (e: DuplicateKeyException) {
                throw alreadyResolved().also { it.addSuppressed(e) }
            }
        // O motivo vai à trilha (sem número de cartão: o DTO o recusa); nenhuma referência da transação.
        audit.created(PaymentsAudit.RECONCILIATION_RESOLUTION, resolution.id) {
            mapOf("itemId" to itemId.toString(), "result" to item.result.name, "reason" to text)
        }
        return resolution
    }

    /**
     * O job diário (D10): ligado e depois da hora local, concilia as datas devidas de cada provedor com fonte e
     * conexão. Desligado, hotel não criado ou antes da hora: nada a fazer, sem log de aviso.
     */
    fun runDaily() {
        val daily = properties.reconciliation.daily
        if (!daily.enabled || hotel.profile() == null) return
        if (clock.instant().atZone(hotel.timezone()).toLocalTime() < daily.time) return
        val yesterday = hotel.currentBusinessDate().minusDays(1)
        providers.transactionCodes.sortedBy { it.value }.forEach { provider ->
            @Suppress("TooGenericExceptionCaught") // um provedor com erro não impede os demais
            try {
                if (connections.current(provider) != null) dailyFor(provider, yesterday)
            } catch (e: Exception) {
                log.warn("Pagamentos: conciliação diária de {} falhou: {}", provider, e.javaClass.name)
            }
        }
    }

    private fun dailyFor(
        provider: PaymentProviderCode,
        yesterday: LocalDate,
    ) {
        var date = store.lastJobDate(provider)?.plusDays(1) ?: yesterday
        var done = 0
        while (date <= yesterday && done < MAX_DATES_PER_ROUND) {
            if (!dailyRun(provider, date)) return
            date = date.plusDays(1)
            done++
        }
    }

    /** Concilia [provider] em [date] pelo job; `false` se o provedor deve parar nesta rodada. */
    private fun dailyRun(
        provider: PaymentProviderCode,
        date: LocalDate,
    ): Boolean =
        try {
            val run = fromProvider(ReconciliationRequest(provider, null, date, date), null)
            val unresolved = unresolvedCount(run)
            if (unresolved > 0) alerts.divergences(provider, date, unresolved)
            true
        } catch (e: ReconciliationSourceFailedException) {
            if (alertedFailures.add(provider to date)) alerts.readFailed(provider, date)
            log.info("Conciliação diária de {} em {}: leitura falhou ({})", provider, date, e.javaClass.simpleName)
            false
        } catch (e: InvalidInputException) {
            // Janela ainda não fechada: volta na rodada seguinte.
            log.info("Conciliação diária de {} em {}: período não conciliável agora ({})", provider, date, e.code)
            false
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            // Qualquer outra falha da data conta como a falha dela: alerta uma vez e para o provedor na rodada.
            if (alertedFailures.add(provider to date)) alerts.readFailed(provider, date)
            log.warn("Pagamentos: conciliação diária de {} em {} falhou: {}", provider, date, e.javaClass.name)
            false
        }

    private fun unresolvedCount(run: ReconciliationRunView): Int {
        if (run.divergenceCount == 0) return 0
        var count = 0
        var after: UUID? = null
        do {
            val page = store.divergentItems(run.id, after, PAGE)
            count += page.count { it.resolution == null }
            after = page.lastOrNull()?.id
        } while (page.size == PAGE)
        return count
    }

    @Suppress("ThrowsCount") // cada recusa tem o seu código
    private fun fromProvider(
        request: ReconciliationRequest,
        executedBy: UserId?,
    ): ReconciliationRunView {
        val window = service.window(request)
        val source = providers.transactions(request.provider)
        if (source == null || connections.current(request.provider) == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.RECONCILIATION_SOURCE_UNAVAILABLE,
                "O provedor não dá as transações de um período ou está sem conexão.",
            )
        }
        val runId = UuidV7.generate()
        val transactions =
            try {
                source.transactions(window.extendedStart, window.extendedEnd, runId.toString())
            } catch (e: PaymentProviderException) {
                if (e.failure == ProviderFailure.NOT_CONFIGURED) {
                    throw BusinessRuleException(
                        PaymentsErrorCodes.RECONCILIATION_SOURCE_UNAVAILABLE,
                        "O provedor está sem conexão.",
                    )
                }
                throw ReconciliationSourceFailedException()
            }
        return service.reconcile(
            runId,
            request,
            ParsedStatement(transactions, 0),
            ReconciliationSource.PROVIDER,
            executedBy,
        )
    }

    private fun statementInvalid(
        cause: Throwable?,
        violations: List<FieldViolation>,
    ) = InvalidInputException(
        PaymentsErrorCodes.RECONCILIATION_STATEMENT_INVALID,
        "O extrato foi recusado inteiro; nada foi gravado.",
        violations,
        cause,
    )

    private fun notFound() =
        NotFoundException(
            PaymentsErrorCodes.RECONCILIATION_NOT_FOUND,
            "A execução ou o item da conciliação não existe.",
        )

    private fun alreadyResolved() =
        ConflictException(
            PaymentsErrorCodes.RECONCILIATION_DIVERGENCE_ALREADY_RESOLVED,
            "A divergência já foi resolvida.",
        )

    private companion object {
        const val MAX_DATES_PER_ROUND = 7
        const val PAGE = 200
        const val MIN_REASON = 3
        const val MAX_REASON = 500
        val log: Logger = LoggerFactory.getLogger(ReconciliationRuns::class.java)
    }
}
