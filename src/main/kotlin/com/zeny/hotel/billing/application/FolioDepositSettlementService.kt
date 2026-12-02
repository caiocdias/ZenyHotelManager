package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.DepositCapture
import com.zeny.hotel.billing.DepositRelease
import com.zeny.hotel.billing.DepositReleaseAction
import com.zeny.hotel.billing.DepositSettlementInProgressException
import com.zeny.hotel.billing.FolioDepositSettlement
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.PaymentType
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.domain.CardAuthorizationRequest
import com.zeny.hotel.billing.domain.DepositCaptureReceipt
import com.zeny.hotel.billing.domain.FolioDepositSettlementRules
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.billing.domain.RefundablePixPayment
import com.zeny.hotel.billing.domain.SettlementDeposit
import com.zeny.hotel.billing.domain.SettlementRefundRequest
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.ExceptionClasses
import com.zeny.hotel.shared.Money
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.zeny.hotel.payments.CardMode as PaymentsCardMode

/**
 * O acerto da caução de uma conta antes do check-out (M7 E27, D2, D3 e D5), para a `BillingApi`, **sem conferir
 * permissão** (o `frontdesk` confere `billing.payments.receive`). [settle] trava a conta (o que serializa dois acertos
 * e o acerto com um pagamento, uma captura, um pedido de reembolso ou o encerramento), recusa com
 * `409 DEPOSIT_SETTLEMENT_IN_PROGRESS` o que ainda está em andamento (caução, captura, liberação, Pix e reembolso) e,
 * com o saldo lido sob a trava, pede as capturas e as liberações do [FolioDepositSettlementRules.plan] e devolve as
 * devoluções sugeridas do excedente Pix (nenhum reembolso é pedido aqui: o cliente pede cada sugestão pela E17); nada
 * sai para o provedor aqui: o envio é de [send], depois da transação.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do acerto; uma leitura por coisa que o segura
class FolioDepositSettlementService(
    private val store: BillingStore,
    private val ledger: PostingLedger,
    private val requests: CardAuthorizationRequestStore,
    private val receipts: ReceiptRequestStore,
    private val refundRequests: RefundRequestStore,
    private val paymentLedger: PaymentLedger,
    private val cardAuthorizations: CardAuthorizationRequestService,
    private val activeCardAuthorizations: ActiveCardAuthorizationRequests,
    private val sending: CardAuthorizationRequestSending,
    private val receiptRequests: ReceiptRequestService,
    private val payments: PaymentsApi,
    private val audit: AuditContext,
) {
    /**
     * Se alguma das contas [folioIds] tem caução integrada `AUTHORIZED` ou ainda `PENDING` (leitura sem trava): a
     * pendente pode ser aprovada até o acerto travar a conta, e o turno nunca é travado depois da conta.
     */
    @Transactional(readOnly = true)
    fun hasCapturable(folioIds: Collection<FolioId>): Boolean =
        folioIds.any { folioId ->
            requests.allOf(folioId).any { authorizationOf(it).status in CAPTURABLE }
        }

    /**
     * Acerta a conta [folioId] (M7 E27). A trilha `billing.folio.deposit-settlement` registra na conta só os ids das
     * capturas e das liberações pedidas (cada uma tem também a entrada própria da E04); sem captura nem liberação (só
     * sugestões, que não gravam nada), nenhuma entrada (`noChanges`). A recusa `409` desfaz tudo e não fica na trilha.
     */
    @Audited(BillingAudit.SETTLE_FOLIO_DEPOSITS)
    @Transactional
    fun settle(folioId: FolioId): FolioDepositSettlement {
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        val deposits = requests.allOf(folio.id).map { it.settlementDeposit() }
        val holds =
            FolioDepositSettlementRules.inProgress(
                deposits,
                receiptsInProgressOf(folio.id),
                refundRequestsOf(folio.id),
            )
        if (!holds.isEmpty()) {
            throw DepositSettlementInProgressException(
                holds.cardAuthorizationRequestIds,
                holds.receiptRequestIds,
                holds.refundRequestIds,
            )
        }
        val balance = ledger.balances(listOf(folio.id))[folio.id] ?: Money.ZERO
        val plan = FolioDepositSettlementRules.plan(balance, deposits, refundablePixPaymentsOf(folio.id))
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
        auditSettlement(folio.id, balance, captures, releases)
        return FolioDepositSettlement(
            folio.id,
            folio.number,
            balance,
            captures,
            releases,
            plan.refundSuggestions,
            plan.remaining,
        )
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

    private fun auditSettlement(
        folioId: FolioId,
        balance: Money,
        captures: List<DepositCapture>,
        releases: List<DepositRelease>,
    ) {
        if (captures.isEmpty() && releases.isEmpty()) {
            audit.noChanges()
            return
        }
        audit.record(
            BillingAudit.FOLIO,
            folioId.value,
            mapOf("balance" to balance.amount.toPlainString()),
            mapOf(
                "balance" to balance.amount.toPlainString(),
                "captureReceiptRequestIds" to captures.map { it.receiptRequestId.value },
                "capturedCardAuthorizationRequestIds" to captures.map { it.cardAuthorizationRequestId.value },
                "releasedCardAuthorizationRequestIds" to releases.map { it.cardAuthorizationRequestId.value },
            ),
        )
    }

    /**
     * Os pedidos de recebimento da conta, de qualquer forma (Pix, cartão TEF ou Smart POS, inclusive os da captura),
     * que podem segurar o acerto: aguardando a cobrança ou "a alocar".
     */
    private fun receiptsInProgressOf(folioId: FolioId): List<DepositCaptureReceipt> =
        listOf(ReceiptRequestStatus.AWAITING_PAYMENT, ReceiptRequestStatus.UNALLOCATED)
            .flatMap { status ->
                allPages({ r: ReceiptRequest -> r.id.value }) { after -> receipts.page(folioId, status, after, PAGE) }
            }.map { it.settlementReceipt() }

    private fun ReceiptRequest.settlementReceipt(): DepositCaptureReceipt {
        val intentId = PaymentIntentId(paymentIntentId)
        val intent = checkNotNull(payments.intent(intentId)) { "Intenção $intentId ausente" }
        return DepositCaptureReceipt(id, status, ReceiptChargeStatus.valueOf(intent.status.name))
    }

    /** Os pedidos de reembolso da conta em andamento (`AWAITING_REFUND` e "a alocar"). */
    private fun refundRequestsOf(folioId: FolioId): List<SettlementRefundRequest> =
        listOf(RefundRequestState.AWAITING_REFUND, RefundRequestState.UNALLOCATED).flatMap { state ->
            allPages(
                { r: RefundRequest -> r.id.value },
            ) { after -> refundRequests.page(folioId, state, after, PAGE) }.map {
                SettlementRefundRequest(it.id, it.status)
            }
        }

    /**
     * Os recebimentos Pix da conta que entraram por um provedor integrado (intenção fora do `MANUAL`), com o
     * reembolsável (o pago menos os reembolsos registrados e os pedidos em andamento, como o pedido de reembolso o
     * confere).
     */
    private fun refundablePixPaymentsOf(folioId: FolioId): List<RefundablePixPayment> =
        allPages(
            { r: PaymentRow -> r.payment.receivedAt to r.payment.id.value },
        ) { after -> paymentLedger.page(folioId, after, PAGE) }
            .filter { it.payment.type == PaymentType.PAYMENT && it.payment.method == PaymentMethod.PIX }
            .filter { row -> row.payment.paymentIntentId?.let(::integrated) == true }
            .map {
                RefundablePixPayment(
                    it.payment.id,
                    it.payment.amount - (it.refunded ?: Money.ZERO) - it.pending,
                    it.payment.receivedAt,
                )
            }

    private fun integrated(intentId: UUID): Boolean =
        checkNotNull(payments.intent(PaymentIntentId(intentId))) { "Intenção $intentId ausente" }.provider !=
            PaymentProviderCode.MANUAL

    /** Todas as páginas de uma leitura por cursor: [read] recebe a chave ([keyOf]) da última linha lida. */
    private fun <T, K> allPages(
        keyOf: (T) -> K,
        read: (K?) -> List<T>,
    ): List<T> {
        val rows = mutableListOf<T>()
        do {
            val page = read(rows.lastOrNull()?.let(keyOf))
            rows += page
        } while (page.size == PAGE)
        return rows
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

        /** A caução que o acerto pode capturar: a aprovada e a pendente (que pode ser aprovada antes da trava). */
        val CAPTURABLE = setOf(CardAuthorizationStatus.AUTHORIZED, CardAuthorizationStatus.PENDING)

        /** O tamanho de cada página lida da conta (as linhas de uma conta são poucas: quase sempre uma página). */
        const val PAGE = 200
    }
}
