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
 * quem lê decifra só o titular, e só do token ativo (o token do provedor nunca é lido de volta nesta etapa).
 */
interface CardTokenStore {
    fun add(row: NewCardTokenRow)

    /** O token; `null` se não existe. */
    fun find(id: CardTokenId): CardToken?

    /** O token com a linha travada (`SELECT … FOR UPDATE`), relido do banco; `null` se não existe. */
    fun findForUpdate(id: CardTokenId): CardToken?

    /** Os tokens do [owner], do mais novo ao mais antigo. */
    fun ofOwner(owner: CardTokenOwner): List<CardToken>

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
}

/**
 * O token de cartão para garantia (D2 da E20 do M7), atrás da [com.zeny.hotel.payments.PaymentsApi]: [register] guarda
 * o token conferido com o provedor de cartão escolhido e o ambiente da conexão dele, [ofOwner] lista e [remove] apaga o
 * token e o titular sob a trava da linha. Sem chamada ao provedor e sem conferir permissão; o dono é opaco. Nada do
 * token nem do titular vai a log, trilha ou exceção.
 */
@Service
@Suppress("LongParameterList") // as portas do token
class CardTokens(
    private val store: CardTokenStore,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val hotel: HotelApi,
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
        audit.track(PaymentsAudit.CARD_TOKEN, id.value) { store.find(id)?.auditState() }
        store.end(id, CardTokenStatus.REMOVED, now(), currentActor.currentOrNull()?.userId)
        return checkNotNull(store.find(id)).view()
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
