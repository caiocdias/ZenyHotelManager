package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.DepositCapture
import com.zeny.hotel.billing.DepositRelease
import com.zeny.hotel.billing.DepositReleaseAction
import com.zeny.hotel.billing.DepositSettlementInProgressException
import com.zeny.hotel.billing.FolioDepositSettlement
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.domain.CardAuthorizationRequest
import com.zeny.hotel.billing.domain.DepositCaptureReceipt
import com.zeny.hotel.billing.domain.FolioDepositSettlementRules
import com.zeny.hotel.billing.domain.SettlementDeposit
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.ExceptionClasses
import com.zeny.hotel.shared.Money
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import com.zeny.hotel.payments.CardMode as PaymentsCardMode

/**
 * O acerto da caução por cartão de uma conta antes do check-out (M7 E27, D2 e D3), para a `BillingApi`, **sem
 * conferir permissão** (o `frontdesk` confere `billing.payments.receive`). [settle] trava a conta (o que serializa dois
 * acertos e o acerto com um pagamento, uma captura ou o encerramento), recusa com `409 DEPOSIT_SETTLEMENT_IN_PROGRESS`
 * o que ainda está em andamento e, com o saldo lido sob a trava, pede as capturas e as liberações do
 * [FolioDepositSettlementRules.plan]; nada sai para o provedor aqui: o envio é de [send], depois da transação.
 */
@Service
@Suppress("LongParameterList") // as portas do acerto
class FolioDepositSettlementService(
    private val store: BillingStore,
    private val ledger: PostingLedger,
    private val requests: CardAuthorizationRequestStore,
    private val receipts: ReceiptRequestStore,
    private val cardAuthorizations: CardAuthorizationRequestService,
    private val activeCardAuthorizations: ActiveCardAuthorizationRequests,
    private val sending: CardAuthorizationRequestSending,
    private val receiptRequests: ReceiptRequestService,
    private val payments: PaymentsApi,
) {
    /** Se alguma das contas [folioIds] tem caução integrada `AUTHORIZED` (leitura sem trava). */
    @Transactional(readOnly = true)
    fun hasCapturable(folioIds: Collection<FolioId>): Boolean =
        folioIds.any { folioId ->
            requests.allOf(folioId).any { authorizationOf(it).status == CardAuthorizationStatus.AUTHORIZED }
        }

    @Transactional
    fun settle(folioId: FolioId): FolioDepositSettlement {
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        val deposits = requests.allOf(folio.id).map { it.settlementDeposit() }
        val holds = FolioDepositSettlementRules.inProgress(deposits)
        if (!holds.isEmpty()) {
            throw DepositSettlementInProgressException(
                holds.cardAuthorizationRequestIds,
                holds.receiptRequestIds,
                holds.refundRequestIds,
            )
        }
        val balance = ledger.balances(listOf(folio.id))[folio.id] ?: Money.ZERO
        val plan = FolioDepositSettlementRules.plan(balance, deposits)
        val captures =
            plan.captures.map {
                val receipt = cardAuthorizations.captureAuthorized(folio.id, it.depositId, it.amount)
                DepositCapture(it.depositId, receipt.id, it.mode, it.amount)
            }
        val releases =
            plan.releases.map {
                if (it.action == DepositReleaseAction.SERVER_RELEASE) {
                    cardAuthorizations.releaseAuthorized(folio.id, it.depositId)
                }
                DepositRelease(it.depositId, it.mode, it.action)
            }
        return FolioDepositSettlement(folio.id, folio.number, balance, captures, releases, emptyList(), plan.remaining)
    }

    /**
     * Envia ao terminal as capturas e as liberações Smart POS do acerto [settlement] (o TEF não tem nada a enviar).
     * **Sem transação** e **nunca lança**: o envio que falha fica pendente (o job do `payments` repete) e vai ao log só
     * com a classe da exceção.
     */
    @Suppress("TooGenericExceptionCaught") // o envio nunca pode virar 500 depois de o acerto existir
    fun send(settlement: FolioDepositSettlement) {
        settlement.captures.filter { it.mode == CardMode.SMART_POS }.forEach {
            try {
                sending.sendCapture(receiptRequests.reread(it.receiptRequestId))
            } catch (e: Exception) {
                log.warn("Acerto: envio da captura {} falhou ({})", it.receiptRequestId, ExceptionClasses.chain(e))
            }
        }
        settlement.releases.filter { it.action == DepositReleaseAction.SERVER_RELEASE }.forEach {
            try {
                sending.sendRelease(cardAuthorizations.reread(it.cardAuthorizationRequestId))
            } catch (e: Exception) {
                log.warn(
                    "Acerto: envio da liberação {} falhou ({})",
                    it.cardAuthorizationRequestId,
                    ExceptionClasses.chain(e),
                )
            }
        }
    }

    private fun authorizationOf(row: CardAuthorizationRequest) =
        checkNotNull(payments.cardAuthorization(CardAuthorizationId(row.cardAuthorizationId))) {
            "Pré-autorização ${row.cardAuthorizationId} ausente"
        }

    /** A caução como o acerto a vê: a situação, o capturado, se segura valor, a captura mais recente e a liberação. */
    private fun CardAuthorizationRequest.settlementDeposit(): SettlementDeposit {
        val read = authorizationOf(this)
        val releaseRequested =
            read.mode == PaymentsCardMode.SMART_POS &&
                payments.cardAuthorizationTerminal(read.id)?.releaseStatus != null
        return SettlementDeposit(
            id,
            CardMode.valueOf(read.mode.name),
            CardAuthorizationRequestStatus.valueOf(read.status.name),
            amount,
            read.capturedAmount,
            activeCardAuthorizations.holdsValue(read),
            read.captureIntentId?.let { intentId ->
                receipts.findByIntent(intentId.value)?.let { receipt ->
                    val intent = checkNotNull(payments.intent(intentId)) { "Intenção $intentId ausente" }
                    DepositCaptureReceipt(receipt.id, receipt.status, ReceiptChargeStatus.valueOf(intent.status.name))
                }
            },
            releaseRequested && read.status != CardAuthorizationStatus.RELEASED,
        )
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(FolioDepositSettlementService::class.java)
    }
}
