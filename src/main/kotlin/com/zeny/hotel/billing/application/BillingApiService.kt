package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.CardPreAuthorizationId
import com.zeny.hotel.billing.CardPreAuthorizationSummary
import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.CashierShiftSummary
import com.zeny.hotel.billing.FolioDepositSettlement
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.FolioOwner
import com.zeny.hotel.billing.FolioSummary
import com.zeny.hotel.billing.IntegratedDepositExpiry
import com.zeny.hotel.billing.IntegratedDepositSummary
import com.zeny.hotel.billing.NewCardPreAuthorization
import com.zeny.hotel.billing.NewFolio
import com.zeny.hotel.billing.NewPosting
import com.zeny.hotel.billing.OwnerBalance
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.PostingSummary
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.TransactionCodeId
import com.zeny.hotel.billing.TransactionCodeKey
import com.zeny.hotel.billing.TransactionCodeSummary
import com.zeny.hotel.billing.domain.PostingCorrections
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.ExceptionClasses
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
import java.util.UUID

/**
 * A [BillingApi]: sem conferir permissão (quem chama já se autorizou), com as mesmas regras, trava, data operacional
 * e trilha da API HTTP ([BillingOperations]).
 */
@Service
@Suppress("TooManyFunctions", "LongParameterList") // a API pública inteira do módulo (BillingApi) e as portas dela
class BillingApiService(
    private val operations: BillingOperations,
    private val store: BillingStore,
    private val ledger: PostingLedger,
    private val directory: BillingDirectory,
    private val cashier: CashierStore,
    private val preAuthorizations: CardPreAuthorizationService,
    private val payments: PaymentLedger,
    private val cardAuthorizations: CardAuthorizationRequestService,
    private val cardAuthorizationSending: CardAuthorizationRequestSending,
    private val receiptRequests: ReceiptRequestService,
    private val receiptCharges: ReceiptRequestCharges,
    private val depositSettlements: FolioDepositSettlementService,
    private val activeCardAuthorizations: ActiveCardAuthorizationRequests,
) : BillingApi {
    @Transactional(readOnly = true)
    override fun transactionCode(id: TransactionCodeId): TransactionCodeSummary? =
        store.transactionCode(id)?.view()?.summary()

    @Transactional(readOnly = true)
    override fun transactionCode(key: TransactionCodeKey): TransactionCodeSummary =
        checkNotNull(store.transactionCode(key)) { "Código pré-carregado $key ausente" }.view().summary()

    @Transactional(readOnly = true)
    override fun folio(id: FolioId): FolioSummary? = store.folio(id)?.let { operations.view(it).summary() }

    @Transactional(readOnly = true)
    override fun foliosOf(owner: FolioOwner): List<FolioSummary> = summariesOf(owner)

    @Transactional(readOnly = true)
    override fun balanceOf(owner: FolioOwner): OwnerBalance = OwnerBalance(owner, summariesOf(owner))

    @Audited(BillingAudit.CLOSE_FOLIO)
    @Transactional
    override fun closeFolio(id: FolioId): FolioSummary = operations.closeFolio(id).summary()

    /** Todas as contas do dono (em páginas), da mais antiga para a mais nova, com o saldo. */
    private fun summariesOf(owner: FolioOwner): List<FolioSummary> {
        val ids = mutableListOf<UUID>()
        do {
            val page = directory.folios(FolioFilter(owner.type, owner.id), ids.lastOrNull(), FOLIO_PAGE)
            ids += page
        } while (page.size == FOLIO_PAGE)
        val folios = store.folios(ids).reversed()
        val balances = ledger.balances(folios.map { it.id })
        return folios.map { it.view(balances[it.id] ?: Money.ZERO).summary() }
    }

    @Audited(BillingAudit.OPEN_FOLIO)
    @Transactional
    override fun openFolio(folio: NewFolio): FolioSummary =
        operations
            .openFolio(FolioOwnerInput(folio.ownerType, folio.ownerId), folio.payerCompanyId, folio.creditLimit)
            .summary()

    @Audited(BillingAudit.CREATE_POSTING)
    @Transactional
    override fun post(
        folioId: FolioId,
        posting: NewPosting,
    ): PostingSummary =
        operations
            .post(
                folioId,
                posting.transactionCodeId,
                posting.quantity,
                posting.unitPrice,
                posting.description,
                posting.source,
                posting.serviceChargeRate,
                posting.sourceReference,
            ).let { it.item.summary(it.serviceCharge) }

    /**
     * Sem `@Transactional`: roda na transação de escrita de quem chama, que segura a trava do turno até o commit
     * (fora de uma, `IllegalStateException`).
     */
    override fun requireOpenShift(user: UserId): CashierShiftSummary {
        check(
            TransactionSynchronizationManager.isActualTransactionActive() &&
                !TransactionSynchronizationManager.isCurrentTransactionReadOnly(),
        ) { "requireOpenShift precisa da transação de escrita de quem recebe (trava o turno até o commit)" }
        return cashier.requireOpenShiftOf(user).summary()
    }

    @Transactional(readOnly = true)
    override fun cashierShift(id: CashierShiftId): CashierShiftSummary? = cashier.shift(id)?.summary()

    override fun registerCardPreAuthorization(
        folioId: FolioId,
        preAuthorization: NewCardPreAuthorization,
    ): CardPreAuthorizationSummary =
        preAuthorizations
            .registerAuthorized(
                folioId,
                PreAuthorizationInput(
                    preAuthorization.amount,
                    preAuthorization.expiresAt,
                    preAuthorization.nsu,
                    preAuthorization.authorizationCode,
                    preAuthorization.cardBrand,
                    preAuthorization.cardLast4,
                ),
            ).summary()

    override fun unsettledCardPreAuthorizations(folioId: FolioId): List<CardPreAuthorizationSummary> =
        preAuthorizations.unsettledOf(folioId)

    override fun releaseCardPreAuthorization(
        folioId: FolioId,
        id: CardPreAuthorizationId,
    ): CardPreAuthorizationSummary = preAuthorizations.releaseAuthorized(folioId, id).summary()

    override fun cardPreAuthorizationsExpiring(
        from: Instant,
        to: Instant,
    ): List<CardPreAuthorizationSummary> = preAuthorizations.expiringBetween(from, to)

    @Transactional(readOnly = true)
    override fun cardAuthorizationRequestsExpiring(
        from: Instant,
        to: Instant,
    ): List<IntegratedDepositExpiry> = activeCardAuthorizations.expiring(from, to)

    @Transactional(readOnly = true)
    override fun netDeposits(folioId: FolioId): Money = netDeposits(listOf(folioId)).getValue(folioId)

    @Transactional(readOnly = true)
    override fun netDeposits(folioIds: Collection<FolioId>): Map<FolioId, Money> {
        if (folioIds.isEmpty()) return emptyMap()
        val sums = payments.netDeposits(folioIds)
        return folioIds.associateWith { sums[it] ?: Money.ZERO }
    }

    override fun requestCardAuthorization(
        folioId: FolioId,
        amount: Money,
        card: CardMode,
        terminal: String?,
        expiresInMinutes: Int?,
    ): IntegratedDepositSummary =
        cardAuthorizations.requestAuthorized(folioId, amount, card, terminal, expiresInMinutes).let {
            IntegratedDepositSummary(it.id, it.folioId, it.mode, it.status, it.amount)
        }

    override fun requestPixDeposit(
        folioId: FolioId,
        amount: Money,
        expiresInMinutes: Int?,
    ): ReceiptRequestId {
        require(expiresInMinutes == null || expiresInMinutes in PIX_DEPOSIT_EXPIRY) {
            "Validade da caução Pix fora de 1 a 60 minutos"
        }
        return receiptRequests.requestAuthorized(folioId, PaymentMethod.PIX.name, amount, false, expiresInMinutes).id
    }

    /**
     * Sem `@Transactional`: o `payments` recusa transação ativa no envio. Cada envio ([CardAuthorizationRequestSending],
     * [ReceiptRequestCharges]) já engole a falha dele; a releitura do pedido de caução antes do envio também pode
     * falhar, e nada escapa daqui.
     */
    @Suppress("TooGenericExceptionCaught") // o envio nunca pode virar 500 depois de a caução existir
    override fun sendDeposit(
        cardAuthorizationRequestId: CardAuthorizationRequestId?,
        receiptRequestId: ReceiptRequestId?,
    ) {
        cardAuthorizationRequestId?.let { id ->
            try {
                cardAuthorizationSending.sendAuthorization(cardAuthorizations.reread(id))
            } catch (e: Exception) {
                log.warn("Pedido de caução {}: envio da caução falhou ({})", id, ExceptionClasses.chain(e))
            }
        }
        receiptRequestId?.let { id ->
            try {
                receiptCharges.send(id)
            } catch (e: Exception) {
                log.warn("Pedido de recebimento {}: envio da caução Pix falhou ({})", id, ExceptionClasses.chain(e))
            }
        }
    }

    override fun hasCapturableDeposits(folioIds: Collection<FolioId>): Boolean =
        depositSettlements.hasCapturable(folioIds)

    override fun settleFolioDeposits(folioId: FolioId): FolioDepositSettlement = depositSettlements.settle(folioId)

    /** Sem `@Transactional`: o `payments` recusa transação ativa no envio; nada escapa (cada envio engole a falha). */
    override fun sendFolioDepositSettlement(settlement: FolioDepositSettlement) = depositSettlements.send(settlement)

    @Transactional(readOnly = true)
    override fun lateCheckOutRemaining(sourceReference: String): Money? =
        ledger.bySourceReference(sourceReference)?.let { PostingCorrections(it, ledger.correctionsOf(it.id)).remaining }

    private companion object {
        /** A validade da caução Pix em minutos (M7 E27, D1): a `BillingApi` confere sozinha, além do DTO. */
        val PIX_DEPOSIT_EXPIRY = 1..60

        /** O tamanho das páginas da leitura das contas de um dono (uma reserva tem poucas). */
        const val FOLIO_PAGE = 200

        val log: Logger = LoggerFactory.getLogger(BillingApiService::class.java)
    }
}
