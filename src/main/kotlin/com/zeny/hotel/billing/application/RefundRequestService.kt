package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.CardReportOutcome
import com.zeny.hotel.billing.CashierShiftStatus
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.FolioStatus
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.RefundProviderStatus
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.RefundSending
import com.zeny.hotel.billing.domain.BillingRules
import com.zeny.hotel.billing.domain.CashierShift
import com.zeny.hotel.billing.domain.Folio
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.PaymentReferences
import com.zeny.hotel.billing.domain.PaymentRefunds
import com.zeny.hotel.billing.domain.PostingStamp
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.RefundSupport
import com.zeny.hotel.payments.RefundView
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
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

/**
 * A devolução do pedido no provedor, como o `billing` a mostra: a situação dela, a do envio e, no estorno do cartão
 * TEF, o prazo do reporte do terminal ([expiresAt]; nulo nos outros).
 */
data class RefundRequestProvider(
    val refundStatus: RefundProviderStatus,
    val sending: RefundSending,
    val expiresAt: Instant?,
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
 * Nenhuma linha em `billing.payment` nasce aqui (RN-03): ela nasce da devolução confirmada ([confirm], pelo
 * `PaymentRefunded`, no turno da H4 ou "a alocar") ou da alocação ([allocate]); a recusada ([fail]) encerra o pedido
 * `FAILED`. No cartão TEF (E25 do M7) o `payments` não envia nada: a devolução fica `REQUESTED` até o terminal reportar
 * o resultado ([reportCardResult]) ou o prazo vencer. Todo caminho trava na mesma ordem: pedido, turno, conta e data
 * operacional. **Ler** exige `billing.folios.read`; o pedido de outra conta é `404`.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do pedido; um passo por caminho
class RefundRequestService(
    private val store: BillingStore,
    private val requests: RefundRequestStore,
    private val cashier: CashierStore,
    private val ledger: PaymentLedger,
    private val operations: BillingOperations,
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
        val support = payments.refundSupport(intentId)
        requireWholeCardRefund(original, refunds, amount, support)
        val cumulative = refunds.requireRefundable(amount)
        requireSupported(support)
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

    /**
     * O estorno de cartão que o `payments` devolve (Smart POS desde a E24, TEF desde a E25 do M7;
     * `refundSupport = SUPPORTED`) é só total: valor diferente do recebimento, ou com reembolso registrado ou em
     * andamento, é `422 REFUND_PARTIAL_NOT_SUPPORTED`, antes da aprovação. O cartão que o `payments` não devolve (TEF
     * desligado ou não confirmado) segue com a resposta dele.
     */
    private fun requireWholeCardRefund(
        original: Payment,
        refunds: PaymentRefunds,
        amount: Money,
        support: RefundSupport,
    ) {
        if (original.method !in PaymentReferences.CARD_METHODS) return
        if (support != RefundSupport.SUPPORTED) return
        if (amount != original.amount || refunds.refunded.isPositive() || refunds.pending.isPositive()) {
            throw BusinessRuleException(
                BillingErrorCodes.REFUND_PARTIAL_NOT_SUPPORTED,
                "O estorno do cartão é só total: peça o valor inteiro do recebimento, sem reembolso anterior.",
            )
        }
    }

    /**
     * O provedor da intenção precisa devolver o recebimento agora, antes da aprovação (como as outras recusas do
     * pedido): sem conexão, `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; que ele não devolve (o cartão TEF não
     * confirmado, a venda Smart POS segura), `422 PAYMENT_REFUND_NOT_SUPPORTED`: os mesmos códigos que o `payments` dá
     * em `requestRefund`.
     */
    private fun requireSupported(support: RefundSupport) {
        when (support) {
            RefundSupport.SUPPORTED -> {
                Unit
            }

            RefundSupport.PROVIDER_NOT_CONFIGURED -> {
                throw BusinessRuleException(
                    PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED,
                    "O provedor do pagamento está sem conexão para devolver este recebimento.",
                )
            }

            RefundSupport.NOT_SUPPORTED -> {
                throw BusinessRuleException(
                    PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED,
                    "O provedor do pagamento não devolve este recebimento.",
                )
            }
        }
    }

    /** O recebimento do provedor `MANUAL` não tem devolução integrada: `422 REFUND_REQUEST_NOT_INTEGRATED`. */
    private fun requireIntegrated(intentId: PaymentIntentId) {
        val intent = checkNotNull(payments.intent(intentId)) { "Intenção $intentId ausente" }
        if (intent.provider == PaymentProviderCode.MANUAL) throw notIntegrated()
    }

    /**
     * Registra a devolução confirmada pelo [event] (D5, H4; chamado pelo [RefundRequestListeners], na transação dele,
     * como o sistema). Sem pedido da devolução, é anomalia e falha (a publicação fica `FAILED`, visível no outbox). Com
     * pedido, travado antes de tudo: se já não aguarda a devolução (reentrega, ou já alocado), nada muda, salvo o
     * pedido `FAILED`, que é anomalia e falha; o valor do evento precisa ser o do pedido (diferente, falha sem
     * registrar). O turno é o guardado no pedido, se ainda aberto, senão o turno aberto de quem pediu, ambos travados;
     * depois a conta. Com turno e conta aberta, a linha `REFUND` nasce na forma, com o motivo e a aprovação do pedido,
     * em nome de quem pediu e com a data operacional travada, e o pedido fica `RECORDED`; sem turno, ou com a conta
     * encerrada, o pedido fica `UNALLOCATED` ("a alocar") com o instante da confirmação, e nenhum turno fechado muda.
     */
    @Audited(BillingAudit.CONFIRM_REFUND)
    @Transactional
    fun confirm(event: PaymentRefunded) {
        val request =
            checkNotNull(requests.forUpdateByRefund(event.refundId)) {
                "Devolução ${event.refundId} confirmada sem pedido de reembolso na conta ${event.targetId}"
            }
        // Devolução confirmada de um pedido já recusado: o dinheiro saiu e o valor ficou liberado; anomalia visível.
        check(request.status != RefundRequestState.FAILED) {
            "Devolução ${event.refundId} confirmada com o pedido ${request.id} já recusado"
        }
        if (!request.awaitingRefund) {
            audit.noChanges()
            return
        }
        check(event.amount == request.amount) {
            "Devolução ${event.refundId} confirmada com valor diferente do pedido ${request.id}"
        }
        audit.track(BillingAudit.REFUND_REQUEST, request.id.value) { request.auditState() }
        val settledAt = event.refundedAt.truncatedTo(ChronoUnit.MICROS)
        // A ordem das travas: pedido, turno, conta e data operacional (no carimbo).
        val shift =
            cashier.shiftForUpdate(request.requestedShiftId)?.takeIf { it.status == CashierShiftStatus.OPEN }
                ?: cashier.openShiftOfForUpdate(request.requestedBy)
        val folio = checkNotNull(store.folioForUpdate(request.folioId)) { "Conta ${request.folioId} ausente" }
        if (shift == null || folio.status != FolioStatus.OPEN) {
            request.markUnallocated(settledAt)
        } else {
            val stamp = operations.stamp().copy(postedBy = request.requestedBy)
            request.markRecorded(record(request, folio, shift, stamp).id, settledAt)
        }
        requests.save(request)
    }

    /**
     * Encerra o pedido cuja devolução o provedor recusou, pelo [event] (D5): `AWAITING_REFUND → FAILED` com o código
     * estável e o instante da recusa, sem linha na conta; o valor volta ao reembolsável. Já `FAILED` (reentrega):
     * nada muda; em outra situação (registrado ou "a alocar"), é anomalia e falha.
     */
    @Audited(BillingAudit.FAIL_REFUND)
    @Transactional
    fun fail(event: PaymentRefundFailed) {
        val request =
            checkNotNull(requests.forUpdateByRefund(event.refundId)) {
                "Devolução ${event.refundId} recusada sem pedido de reembolso na conta ${event.targetId}"
            }
        if (request.status == RefundRequestState.FAILED) {
            audit.noChanges()
            return
        }
        check(
            request.awaitingRefund,
        ) { "Devolução ${event.refundId} recusada com o pedido ${request.id} ${request.status}" }
        audit.track(BillingAudit.REFUND_REQUEST, request.id.value) { request.auditState() }
        request.markFailed(event.code, event.failedAt.truncatedTo(ChronoUnit.MICROS))
        requests.save(request)
    }

    /**
     * Aloca a linha de reembolso "a alocar" do pedido [id] (D6): `billing.payments.refund` (quem pode reembolsar aloca
     * o reembolso já aprovado, sem novo step-up); o pedido travado, só `UNALLOCATED` (`409
     * REFUND_REQUEST_NOT_UNALLOCATED`); o turno aberto de quem aloca travado (`422 CASHIER_SHIFT_REQUIRED`) e a conta
     * aberta travada (`409 FOLIO_CLOSED`). A linha nasce no turno e em nome de quem aloca, com a data operacional
     * corrente, e o pedido fica `RECORDED`.
     */
    @Audited(BillingAudit.ALLOCATE_REFUND)
    @Transactional
    fun allocate(
        folioId: FolioId,
        id: RefundRequestId,
    ): RefundRequestView {
        authorization.require(BillingPermissions.PAYMENTS_REFUND)
        val request = requests.forUpdate(id)?.takeIf { it.folioId == folioId } ?: throw refundRequestNotFound()
        request.requireUnallocated()
        audit.track(BillingAudit.REFUND_REQUEST, request.id.value) { request.auditState() }
        val shift = cashier.requireOpenShiftOf(currentActor.current().userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        request.markAllocated(record(request, folio, shift, operations.stamp()).id)
        requests.save(request)
        return request.view()
    }

    /**
     * Grava a linha `REFUND` do [request] no [shift] e na conta [folio]: a forma, o depósito, o motivo e a aprovação
     * do pedido. O reembolsável exclui o próprio pedido, que ainda conta como em andamento (senão um pedido do valor
     * total se recusaria a si mesmo).
     */
    private fun record(
        request: RefundRequest,
        folio: Folio,
        shift: CashierShift,
        stamp: PostingStamp,
    ): Payment {
        val original = checkNotNull(ledger.payment(request.paymentId)) { "Recebimento ${request.paymentId} ausente" }
        val refunds =
            PaymentRefunds(
                original,
                ledger.refundsOf(request.paymentId),
                requests.pendingAmountOf(request.paymentId, excluding = request.id),
            )
        val line =
            refunds.refund(folio, request.amount, request.reason, PaymentReferences(), shift, stamp, request.approval)
        audit.created(BillingAudit.PAYMENT, line.id.value) { line.auditState() }
        ledger.add(line)
        store.markChanged(folio)
        return line
    }

    /**
     * Aplica o resultado do estorno do cartão TEF que o terminal reportou para o pedido [id] da conta [folioId] (E25 do
     * M7, o contrato de duas fases da E03): `billing.folios.read` e depois `billing.payments.refund` **ou** ser quem
     * pediu este estorno (a aprovação do superior já cobriu a ação, sem nova aprovação). O pedido é desta conta (`404
     * REFUND_REQUEST_NOT_FOUND`) e de cartão TEF, sem operação de terminal (`409 REFUND_REQUEST_NOT_TEF`: o Pix e o
     * Smart POS são confirmados pelo provedor), sem reportar nada ao `payments`. A situação do pedido não é conferida:
     * o `payments` decide, pelo terminal e o NSU, o replay, a divergência ou o `409 CARD_REPORT_CONFLICT`. Nada é
     * gravado no `billing` aqui, que, como na E03, não grava entrada própria na trilha (`noChanges`): quem reportou
     * fica na trilha `payments.refund.card-report` do `payments`. O reembolso aprovado entra na conta pelo
     * `PaymentRefunded` ([confirm]).
     */
    @Audited(BillingAudit.REPORT_REFUND_CARD_RESULT)
    @Transactional
    fun reportCardResult(
        folioId: FolioId,
        id: RefundRequestId,
        report: CardReport,
    ): CardReportOutcome {
        authorization.require(BillingPermissions.FOLIOS_READ)
        val request = requests.find(id)?.takeIf { it.folioId == folioId } ?: throw refundRequestNotFound()
        if (currentActor.current().userId !=
            request.requestedBy
        ) {
            authorization.require(BillingPermissions.PAYMENTS_REFUND)
        }
        requireTef(request)
        audit.noChanges()
        return CardReportOutcome.valueOf(payments.reportCardRefundResult(request.refundId, report).name)
    }

    /** O pedido de cartão cuja intenção não tem operação de terminal é TEF; o Pix e o Smart POS: `409`. */
    private fun requireTef(request: RefundRequest) {
        val intentId = ledger.payment(request.paymentId)?.paymentIntentId?.let(::PaymentIntentId)
        val tef =
            request.method in PaymentReferences.CARD_METHODS &&
                intentId != null &&
                payments.terminalOperation(intentId) == null
        if (!tef) {
            throw ConflictException(
                BillingErrorCodes.REFUND_REQUEST_NOT_TEF,
                "O estorno do pedido não é do cartão TEF: o provedor o confirma, não o terminal.",
            )
        }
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
            .let { rows ->
                // Uma chamada ao `payments` pela página inteira, nunca uma por linha (E33 do M7).
                val refunds = if (rows.items.isEmpty()) emptyMap() else payments.refunds(rows.items.map { it.refundId })
                rows.map { it.view(refunds[it.refundId]) }
            }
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
                    it.expiresAt,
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
