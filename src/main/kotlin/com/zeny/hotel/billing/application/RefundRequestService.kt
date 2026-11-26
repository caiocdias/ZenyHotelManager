package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.RefundProviderStatus
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.RefundSending
import com.zeny.hotel.billing.domain.BillingRules
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.PaymentRefunds
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.RefundView
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import com.zeny.hotel.shared.UserId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Um pedido de reembolso lido, com o que o `payments` sabe da devolução ([provider], nulo se ela não existe mais). Sem
 * o motivo (texto livre) e sem dado do provedor; o [refundId] é interno, para o envio.
 */
data class RefundRequestView(
    val id: RefundRequestId,
    val folioId: FolioId,
    val paymentId: PaymentId,
    val method: PaymentMethod,
    val amount: Money,
    val deposit: Boolean,
    val status: RefundRequestState,
    val requestedBy: UserId,
    val requestedAt: Instant,
    val approvalId: UUID?,
    val approvedBy: UserId?,
    val settledAt: Instant?,
    val failureCode: String?,
    val refundPaymentId: PaymentId?,
    val refundId: UUID,
    val provider: RefundRequestProvider?,
)

/** A devolução do pedido no provedor, como o `billing` a mostra: a situação dela e a do envio. */
data class RefundRequestProvider(
    val refundStatus: RefundProviderStatus,
    val sending: RefundSending,
)

/**
 * Pedido de reembolso integrado na conta (E17 do M7, D2). **Pedir** ([RefundRequestService.request], transacional) é
 * uma ação sensível (a do reembolso manual: `billing.payments.refund`, limite `maxAmount` sobre o total reembolsado e
 * em andamento, step-up por aprovação de superior): confere o valor e o motivo, trava o turno aberto do próprio usuário
 * (`422 CASHIER_SHIFT_REQUIRED`) e depois a conta aberta (`409 FOLIO_CLOSED`: a ordem das travas), o recebimento da
 * conta (`400 UNKNOWN_PAYMENT`), que precisa ter entrado por um provedor integrado (`422
 * REFUND_REQUEST_NOT_INTEGRATED`) e ter reembolsável para o valor, contando os pedidos em andamento (`422
 * REFUND_EXCEEDS_REFUNDABLE`); pede a devolução ao `payments` (`requestRefund`, que só enfileira: nada sai para o
 * provedor aqui) e grava o pedido; o envio ao provedor é do [RefundRequestSending], depois que a transação retorna.
 * Nenhuma linha em `billing.payment` nasce aqui (RN-03). **Ler** exige `billing.folios.read`; o pedido de outra conta é
 * `404`.
 */
@Service
@Suppress("LongParameterList") // as portas do pedido
class RefundRequestService(
    private val store: BillingStore,
    private val requests: RefundRequestStore,
    private val cashier: CashierStore,
    private val ledger: PaymentLedger,
    private val payments: PaymentsApi,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede a devolução de [amount] do recebimento [paymentId] da conta [folioId], com o [reason] (texto livre, até 200
     * caracteres) e a aprovação de superior do [approvalToken], se o usuário não cobre a ação sozinho. Devolve o pedido
     * `AWAITING_REFUND`, com a devolução ainda por enviar.
     */
    @Audited(BillingAudit.REQUEST_REFUND)
    @Transactional
    fun request(
        folioId: FolioId,
        paymentId: PaymentId,
        amount: Money,
        reason: String?,
        approvalToken: String?,
    ): RefundRequestView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        PaymentDraft.requireAmount("amount", amount)
        val text = Payment.reason(reason)
        val userId = currentActor.current().userId
        // O turno antes da conta (a ordem das travas): um fechamento simultâneo espera o pedido.
        val shift = cashier.requireOpenShiftOf(userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val original = ledger.payment(paymentId)?.takeIf { it.folioId == folioId } ?: throw unknownPayment()
        val refunds = PaymentRefunds(original, ledger.refundsOf(paymentId), requests.pendingAmountOf(paymentId))
        refunds.requireReceipt()
        val intentId = PaymentIntentId(checkNotNull(original.paymentIntentId) { "Recebimento $paymentId sem intenção" })
        requireIntegrated(intentId)
        val cumulative = refunds.requireRefundable(amount)
        val approval = authorization.authorizeRefund(paymentId, cumulative, approvalToken)
        val refund = payments.requestRefund(intentId, amount)
        val request =
            RefundRequest.request(
                original,
                amount,
                text,
                refund.refundId,
                shift,
                userId,
                approval,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        audit.created(BillingAudit.REFUND_REQUEST, request.id.value) { request.auditState() }
        requests.add(request)
        return request.view(refund)
    }

    /** O recebimento do provedor `MANUAL` não tem devolução integrada: `422 REFUND_REQUEST_NOT_INTEGRATED`. */
    private fun requireIntegrated(intentId: PaymentIntentId) {
        val intent = checkNotNull(payments.intent(intentId)) { "Intenção $intentId ausente" }
        if (intent.provider == PaymentProviderCode.MANUAL) throw notIntegrated()
    }

    @Transactional(readOnly = true)
    fun get(
        folioId: FolioId,
        id: RefundRequestId,
    ): RefundRequestView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        return (requests.find(id)?.takeIf { it.folioId == folioId } ?: throw refundRequestNotFound()).view()
    }

    @Transactional(readOnly = true)
    fun list(
        folioId: FolioId,
        status: RefundRequestState?,
        page: PageParams,
    ): CursorPage<RefundRequestView> {
        authorization.require(BillingPermissions.FOLIOS_READ)
        store.folio(folioId) ?: throw folioNotFound()
        val rows = requests.page(folioId, status, page.decodedCursor()?.uuid(0), page.limit + 1)
        return CursorPage
            .fromRows(rows, page.limit) { PageCursor.of(it.id.toString()) }
            .map { it.view() }
    }

    /**
     * O pedido relido depois do envio da devolução, sem conferir permissão nem conta (quem chama acabou de pedir; o
     * [RefundRequestSending] só o usa com o id que recebeu). Pedido inexistente: `404 REFUND_REQUEST_NOT_FOUND`.
     */
    @Transactional(readOnly = true)
    fun reread(id: RefundRequestId): RefundRequestView = (requests.find(id) ?: throw refundRequestNotFound()).view()

    private fun RefundRequest.view(): RefundRequestView = view(payments.refund(refundId))

    private fun RefundRequest.view(refund: RefundView?): RefundRequestView =
        RefundRequestView(
            id,
            folioId,
            paymentId,
            method,
            amount,
            deposit,
            status,
            requestedBy,
            requestedAt,
            approval?.approvalId,
            approval?.approvedBy,
            settledAt,
            failureCode,
            refundPaymentId,
            refundId,
            refund?.let {
                RefundRequestProvider(
                    RefundProviderStatus.valueOf(it.status.name),
                    RefundSending.valueOf(it.requestStatus.name),
                )
            },
        )
}

internal fun refundRequestNotFound() =
    NotFoundException(BillingErrorCodes.REFUND_REQUEST_NOT_FOUND, "Pedido de reembolso não encontrado nesta conta.")

/** `400 UNKNOWN_PAYMENT` no campo `paymentId`: o de outra conta é tratado como inexistente, para não revelá-lo. */
private fun unknownPayment() =
    BillingRules.invalid(BillingErrorCodes.UNKNOWN_PAYMENT, "paymentId", "Recebimento não encontrado nesta conta.")

private fun notIntegrated() =
    BusinessRuleException(
        BillingErrorCodes.REFUND_REQUEST_NOT_INTEGRATED,
        "Este recebimento não entrou por um provedor com devolução integrada; use o reembolso manual.",
    )
