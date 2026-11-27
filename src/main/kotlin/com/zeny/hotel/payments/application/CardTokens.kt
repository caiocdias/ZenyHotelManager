package com.zeny.hotel.payments.application

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.NewCardToken
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.cardTokenInvalid
import com.zeny.hotel.payments.domain.CardToken
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.UserId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/**
 * Um token novo para gravar (`payments.card_token`): o [token] conferido, o provedor e o ambiente escolhidos no
 * registro e a criação. O `toString` do [token] não mostra o token do provedor nem o titular.
 */
data class NewCardTokenRow(
    val id: CardTokenId,
    val token: NewCardToken,
    val provider: PaymentProviderCode,
    val environment: PaymentProviderEnvironment,
    val createdAt: Instant,
    val createdBy: UserId?,
)

/**
 * Os tokens de cartão (`payments.card_token`) na transação corrente. Quem grava cifra o token e o titular em campo;
 * quem lê decifra só o titular, e só do token ativo (o token do provedor nunca é lido de volta nesta etapa); a leitura
 * travada e a da trilha não decifram nada.
 */
interface CardTokenStore {
    fun add(row: NewCardTokenRow)

    /** O token, com o titular decifrado se ativo; `null` se não existe. */
    fun find(id: CardTokenId): CardToken?

    /**
     * O token **sem o titular** (nada é decifrado: um cifrado cuja chave saiu do anel não impede a trilha); `null` se
     * não existe.
     */
    fun findWithoutHolder(id: CardTokenId): CardToken?

    /**
     * O token com a linha travada (`SELECT … FOR UPDATE`), relido do banco, **sem o titular** (nada é decifrado: um
     * cifrado que não decifra não impede a remoção nem o expurgo); `null` se não existe.
     */
    fun findForUpdate(id: CardTokenId): CardToken?

    /** Os tokens do [owner], do mais novo ao mais antigo. */
    fun ofOwner(owner: CardTokenOwner): List<CardToken>

    /**
     * Os tokens `ACTIVE` do [owner] com as linhas travadas (`SELECT … FOR UPDATE`, em ordem de id), **sem o titular**:
     * um token encerrado por outra transação enquanto a trava esperava não volta (o banco confere a situação de novo).
     */
    fun activeOfOwnerForUpdate(owner: CardTokenOwner): List<CardToken>

    /** Grava (ou limpa, com `null`) o prazo de expurgo pelo fim do dono do token ativo [id], com a linha travada. */
    fun setPurgeAfter(
        id: CardTokenId,
        purgeAfter: Instant?,
    )

    /**
     * Encerra o token ativo [id] como [status] (`REMOVED` ou `PURGED`) em [endedAt], por [endedBy] (nulo: o sistema),
     * apagando o token e o titular. Chame com a linha travada e conferida.
     */
    fun end(
        id: CardTokenId,
        status: CardTokenStatus,
        endedAt: Instant,
        endedBy: UserId?,
    )

    /**
     * Até [limit] tokens ativos devidos ao expurgo em [now] (D3 da E20 do M7): os que passaram do teto (a validade,
     * `ano × 12 + mês`, anterior ao mês de corte [ceilingCutoff], [CardToken.ceilingCutoff]) e os com o prazo pelo fim
     * do dono (`purge_after`) igual ou anterior a [now]; os de validade mais antiga primeiro. Sem trava: quem expurga
     * trava e confere de novo.
     */
    fun dueForPurge(
        now: Instant,
        ceilingCutoff: Int,
        limit: Int,
    ): List<CardTokenId>
}

/**
 * O token de cartão para garantia (D2 e D3 da E20 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: [register]
 * guarda o token conferido com o provedor de cartão escolhido e o ambiente da conexão dele, [ofOwner] lista e [remove]
 * apaga o token e o titular sob a trava da linha; [schedulePurge] e [cancelPurge] gravam e limpam, sob a mesma trava, o
 * prazo de expurgo pelo fim do dono (a retenção pela finalidade); [purge] expurga, sob a mesma trava, o token ativo
 * que passou do teto da retenção ou desse prazo (o job `payments-card-token-purge` seleciona os devidos por
 * [dueForPurge]). Sem chamada ao provedor e sem conferir permissão; o dono é opaco. Nada do token nem do titular vai a
 * log, trilha ou exceção.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do token; o registro, a remoção e a retenção
class CardTokens(
    private val store: CardTokenStore,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val hotel: HotelApi,
    private val properties: PaymentsProperties,
    private val audit: AuditContext,
    private val currentActor: CurrentActor,
    private val clock: Clock,
) {
    /**
     * Grava o [token] (ver [com.zeny.hotel.payments.PaymentsApi.registerCardToken]): cartão vencido no fuso do hotel,
     * `400 PAYMENT_CARD_TOKEN_INVALID`; sem provedor de cartão com conexão, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`.
     */
    @Audited(PaymentsAudit.REGISTER_CARD_TOKEN)
    @Transactional
    fun register(token: NewCardToken): CardTokenView {
        val now = now()
        requireNotExpired(token, now)
        val id = CardTokenId.new()
        val (code, environment) = configuredProvider()
        store.add(NewCardTokenRow(id, token, code, environment, now, currentActor.currentOrNull()?.userId))
        val saved = checkNotNull(store.find(id))
        audit.created(PaymentsAudit.CARD_TOKEN, id.value) { saved.auditState() }
        return saved.view()
    }

    @Transactional(readOnly = true)
    fun ofOwner(owner: CardTokenOwner): List<CardTokenView> = store.ofOwner(owner).map(CardToken::view)

    /** Remove o token (ver [com.zeny.hotel.payments.PaymentsApi.removeCardToken]), sob a trava da linha. */
    @Audited(PaymentsAudit.REMOVE_CARD_TOKEN)
    @Transactional
    fun remove(
        owner: CardTokenOwner,
        id: CardTokenId,
    ): CardTokenView {
        val token =
            store.findForUpdate(id)?.takeIf { it.owner == owner }
                ?: throw NotFoundException(PaymentsErrorCodes.CARD_TOKEN_NOT_FOUND, "Token de cartão não encontrado.")
        if (token.status != CardTokenStatus.ACTIVE) {
            throw ConflictException(PaymentsErrorCodes.CARD_TOKEN_NOT_ACTIVE, "O token de cartão já foi removido.")
        }
        audit.track(PaymentsAudit.CARD_TOKEN, id.value) { store.findWithoutHolder(id)?.auditState() }
        store.end(id, CardTokenStatus.REMOVED, now(), currentActor.currentOrNull()?.userId)
        return checkNotNull(store.find(id)).view()
    }

    /**
     * Dá o prazo de expurgo pela finalidade (ver [com.zeny.hotel.payments.PaymentsApi.scheduleCardTokenPurge]): trava
     * os tokens ativos do [owner] e grava, em cada um sem prazo, [endedAt] mais a janela
     * `zeny.payments.card-tokens.retention-after-end`; os que já têm prazo ficam como estão.
     */
    @Audited(PaymentsAudit.SCHEDULE_CARD_TOKEN_PURGE)
    @Transactional
    fun schedulePurge(
        owner: CardTokenOwner,
        endedAt: Instant,
    ): Int {
        val purgeAfter = endedAt.truncatedTo(ChronoUnit.MICROS) + properties.cardTokens.retentionAfterEnd
        return changePurgeAfter(owner, purgeAfter) { it.purgeAfter == null }
    }

    /** Limpa o prazo pela finalidade (ver [com.zeny.hotel.payments.PaymentsApi.cancelCardTokenPurge]), sob trava. */
    @Audited(PaymentsAudit.CANCEL_CARD_TOKEN_PURGE)
    @Transactional
    fun cancelPurge(owner: CardTokenOwner): Int = changePurgeAfter(owner, null) { it.purgeAfter != null }

    /** Até [limit] tokens ativos devidos ao expurgo agora, no fuso do hotel (sem trava; [purge] confere de novo). */
    @Transactional(readOnly = true)
    fun dueForPurge(limit: Int): List<CardTokenId> {
        val now = now()
        return store.dueForPurge(
            now,
            CardToken.ceilingCutoff(now, hotel.timezone(), properties.cardTokens.retention),
            limit,
        )
    }

    /**
     * Expurga o token [id] (D3 da E20 do M7; ator: o sistema): trava a linha e, se ele ainda está `ACTIVE` e já passou
     * do teto (o fim da validade no fuso do hotel mais `zeny.payments.card-tokens.retention`) ou do prazo pelo fim do
     * dono (`purgeAfter`), o encerra como `PURGED`, com o token e o titular apagados, e devolve `true`. Senão
     * (inexistente, removido ou expurgado no meio, ou ainda no prazo), nada muda, nada vai à trilha e a resposta é
     * `false`. Nada é decifrado: um titular cuja chave saiu do anel não impede o expurgo.
     */
    @Audited(PaymentsAudit.PURGE_CARD_TOKEN)
    @Transactional
    fun purge(id: CardTokenId): Boolean {
        val now = now()
        val token = store.findForUpdate(id)
        if (token == null || token.status != CardTokenStatus.ACTIVE || !token.isDue(now)) {
            audit.noChanges()
            return false
        }
        audit.track(PaymentsAudit.CARD_TOKEN, id.value) { store.findWithoutHolder(id)?.auditState() }
        store.end(id, CardTokenStatus.PURGED, now, null)
        return true
    }

    /** Passou do teto pela validade ou do prazo pelo fim do dono em [now]. */
    private fun CardToken.isDue(now: Instant): Boolean =
        now >= ceiling(hotel.timezone(), properties.cardTokens.retention) || purgeAfter?.let { now >= it } == true

    /**
     * Grava [purgeAfter] (ou limpa, com `null`) nos tokens ativos do [owner], travados, que passam em [due]: uma
     * entrada na trilha por token mudado; nenhum, nenhuma entrada. Devolve quantos mudaram.
     */
    private fun changePurgeAfter(
        owner: CardTokenOwner,
        purgeAfter: Instant?,
        due: (CardToken) -> Boolean,
    ): Int {
        val changed = store.activeOfOwnerForUpdate(owner).filter(due)
        if (changed.isEmpty()) {
            audit.noChanges()
            return 0
        }
        changed.forEach { token ->
            audit.track(PaymentsAudit.CARD_TOKEN, token.id.value) { store.findWithoutHolder(token.id)?.auditState() }
            store.setPurgeAfter(token.id, purgeAfter)
        }
        return changed.size
    }

    /** O cartão vale até o fim do mês da validade no fuso do hotel; vencido, `400 PAYMENT_CARD_TOKEN_INVALID`. */
    private fun requireNotExpired(
        token: NewCardToken,
        now: Instant,
    ) {
        val zone = hotel.timezone()
        if (now >= CardToken.validUntil(token.expiryYear, token.expiryMonth, zone)) {
            val field = if (token.expiryYear < YearMonth.from(now.atZone(zone)).year) "expiryYear" else "expiryMonth"
            throw cardTokenInvalid(field, "O cartão já venceu.")
        }
    }

    /** O provedor de cartão escolhido, com conexão, e o ambiente dela; senão `422`. */
    private fun configuredProvider(): Pair<PaymentProviderCode, PaymentProviderEnvironment> {
        val code = providers.card()?.code
        val connection = code?.let(connections::current)
        if (code == null || connection == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED,
                "Não há provedor de cartão configurado e ligado para guardar o token.",
            )
        }
        return code to connection.environment
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)
}
