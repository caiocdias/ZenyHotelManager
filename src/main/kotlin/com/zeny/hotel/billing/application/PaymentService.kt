package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.CardPreAuthorizationId
import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.PaymentType
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.domain.BillingRules
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.PaymentReferences
import com.zeny.hotel.billing.domain.PaymentRefunds
import com.zeny.hotel.billing.domain.PostingApproval
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.payments.CardReportOutcome
import com.zeny.hotel.payments.NewPaymentIntent
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.RefundSupport
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.LimitAmount
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.PageCursor
import com.zeny.hotel.shared.PageParams
import com.zeny.hotel.shared.SensitiveAction
import com.zeny.hotel.shared.SensitiveAuthorization
import com.zeny.hotel.shared.UserId
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A finalidade e o destino das intenções de pagamento que o `billing` inicia (opacos para o `payments`). */
object BillingPaymentIntents {
    /** O destino: a conta. */
    const val FOLIO_TARGET = "billing.folio"

    /** Recebimento comum na conta. */
    val FOLIO_PAYMENT = PaymentPurpose("billing.folio-payment")

    /** Depósito (sinal antes da chegada, RF-CTA-07). */
    val FOLIO_DEPOSIT = PaymentPurpose("billing.folio-deposit")
}

/** Um recebimento como chega da API: a forma pelo nome (o `CITY_LEDGER` é recusado no domínio). */
data class PaymentInput(
    val method: String,
    val amount: Money,
    val tendered: Money? = null,
    val deposit: Boolean = false,
    val nsu: String? = null,
    val authorizationCode: String? = null,
    val cardBrand: String? = null,
    val cardLast4: String? = null,
)

/** Um pagamento ou reembolso lido; no recebimento, o total reembolsado e o que ainda é reembolsável. */
data class PaymentView(
    val id: PaymentId,
    val folioId: FolioId,
    val type: PaymentType,
    val method: PaymentMethod,
    val amount: Money,
    val tendered: Money?,
    val change: Money?,
    val deposit: Boolean,
    val nsu: String?,
    val authorizationCode: String?,
    val cardBrand: String?,
    val cardLast4: String?,
    val paymentIntentId: UUID?,
    val refundOfId: PaymentId?,
    val reason: String?,
    val cashierShiftId: CashierShiftId,
    val businessDate: LocalDate,
    val receivedAt: Instant,
    val receivedBy: UserId,
    val approvalId: UUID?,
    val approvedBy: UserId?,
    val refunded: Money?,
    val refundable: Money?,
    val preAuthorizationId: CardPreAuthorizationId? = null,
    val card: CardInfo? = null,
)

/**
 * Pagamentos na conta (RF-CTA-06, 07, 10 e 15, RF-PAG-03, H1 e H13 do M3, M3 E08; decisões do usuário em 2026-10-19).
 *
 * - **Receber** (`billing.payments.receive`): no turno de caixa aberto do próprio usuário (sem turno,
 *   `422 CASHIER_SHIFT_REQUIRED`), travado antes da conta; a conta aberta e travada; o valor aplicado pode passar do
 *   saldo devedor (a conta fica credora); troco só no dinheiro (o valor entregue menos o aplicado; o esperado do turno
 *   soma só o aplicado); depósito por marcação explícita. O recebimento passa pela intenção de pagamento do `payments`
 *   (H1): o provedor `MANUAL` a confirma na hora, na mesma transação, e o `PaymentSucceeded` vai ao outbox; o
 *   pagamento imutável nasce dela ([Payment.paymentIntentId], único).
 * - **Reembolsar** (ação **sensível** `billing.payment.refund`, `billing.payments.refund` com o limite `maxAmount`
 *   sobre o total reembolsado do pagamento): exige antes `billing.folios.read`; sempre na forma do recebimento, no
 *   turno aberto de quem devolve; até o reembolsável (`422 REFUND_EXCEEDS_REFUNDABLE`, conferido com a conta travada,
 *   então dois reembolsos simultâneos nunca passam do pago) e antes do step-up.
 */
@Service
@Suppress("LongParameterList") // as portas que os pagamentos usam
class PaymentService(
    private val operations: BillingOperations,
    private val store: BillingStore,
    private val ledger: PaymentLedger,
    private val cashier: CashierStore,
    private val refundRequests: RefundRequestStore,
    private val payments: PaymentsApi,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditContext,
) {
    @Transactional(readOnly = true)
    fun list(
        folioId: FolioId,
        page: PageParams,
    ): CursorPage<PaymentView> {
        authorization.require(BillingPermissions.FOLIOS_READ)
        store.folio(folioId) ?: throw folioNotFound()
        val after = page.decodedCursor()?.let { it.instant(0) to it.uuid(1) }
        return CursorPage
            .fromRows(ledger.page(folioId, after, page.limit + 1), page.limit) {
                PageCursor.of(it.payment.receivedAt.toString(), it.payment.id.toString())
            }.let { rows ->
                // Uma chamada ao `payments` pela página inteira, nunca uma por linha (E33 do M7).
                val cards = cardsOf(rows.items.map { it.payment })
                rows.map { it.view(cards[it.payment.id]) }
            }
    }

    @Transactional(readOnly = true)
    fun get(
        folioId: FolioId,
        id: PaymentId,
    ): PaymentView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        return (ledger.row(id)?.takeIf { it.payment.folioId == folioId } ?: throw paymentNotFound()).withCard()
    }

    /** Recebe na conta, no turno aberto do próprio usuário, pela intenção de pagamento `MANUAL` (H1). */
    @Audited(BillingAudit.RECEIVE_PAYMENT)
    @Transactional
    fun receive(
        folioId: FolioId,
        input: PaymentInput,
    ): PaymentView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val draft =
            PaymentDraft.of(
                input.method,
                input.amount,
                input.tendered,
                input.deposit,
                input.nsu,
                input.authorizationCode,
                input.cardBrand,
                input.cardLast4,
            )
        // O turno antes da conta (a ordem das travas, E07): um fechamento simultâneo espera o recebimento.
        val shift = cashier.requireOpenShiftOf(currentActor.current().userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val intent =
            payments.start(
                NewPaymentIntent(
                    if (draft.deposit) BillingPaymentIntents.FOLIO_DEPOSIT else BillingPaymentIntents.FOLIO_PAYMENT,
                    PaymentTarget(BillingPaymentIntents.FOLIO_TARGET, folio.id.value),
                    draft.amount,
                    PaymentProviderCode.MANUAL,
                    draft.references.providerReference,
                ),
            )
        check(intent.status == PaymentIntentStatus.SUCCEEDED) { "Intenção manual ${intent.id} não confirmada" }
        val payment = Payment.receive(folio, draft, shift, intent.id.value, operations.stamp())
        record(payment)
        store.markChanged(folio)
        return checkNotNull(ledger.row(payment.id)).withCard()
    }

    /**
     * Reembolsa [amount] do recebimento [id] (RF-CTA-15), na mesma forma, no turno aberto de quem devolve, com o motivo
     * e os dados da devolução feita fora (NSU, autorização). Ação sensível com o limite `maxAmount` sobre o total
     * reembolsado do pagamento (os reembolsos já feitos, por qualquer usuário, mais este). No recebimento integrado
     * que o provedor ainda devolveria, só com a prova da recusa [refusalProof] (E32 do M7,
     * [requireManualRefundAllowed]).
     */
    @Audited(BillingAudit.REFUND_PAYMENT)
    @Transactional
    @Suppress("LongParameterList") // os dados do reembolso
    fun refund(
        folioId: FolioId,
        id: PaymentId,
        amount: Money,
        reason: String?,
        nsu: String?,
        authorizationCode: String?,
        approvalToken: String?,
        refusalProof: RefundRequestId? = null,
    ): PaymentView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        PaymentDraft.requireAmount("amount", amount)
        val text = Payment.reason(reason)
        val shift = cashier.requireOpenShiftOf(currentActor.current().userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val original = ledger.payment(id)?.takeIf { it.folioId == folioId } ?: throw paymentNotFound()
        val references = PaymentReferences.of(original.method, nsu, authorizationCode)
        val pending = refundRequests.pendingAmountOf(id)
        requireManualRefundAllowed(original, pending, amount, refusalProof)
        val refunds = PaymentRefunds(original, ledger.refundsOf(id), pending)
        val cumulative = refunds.requireRefundable(amount)
        val approval = authorization.authorizeRefund(id, cumulative, approvalToken)
        val refund = refunds.refund(folio, amount, text, references, shift, operations.stamp(), approval)
        record(refund)
        store.markChanged(folio)
        return checkNotNull(ledger.row(refund.id)).view()
    }

    /**
     * O reembolso manual de um recebimento integrado (H14 c, D5 da E03 do M7): se a intenção não é `MANUAL`, só passa
     * sem pedido de reembolso integrado em andamento e se o `payments` provar que não devolve por ela agora
     * (`NOT_SUPPORTED`, como a intenção não confirmada, ou `PROVIDER_NOT_CONFIGURED`, o provedor ou o TEF desligado)
     * ou, desde a E32 do M7, com a prova da recusa [proof]; senão `422 REFUND_REQUIRES_PROVIDER`. A prova, quando
     * vem, é sempre conferida: um pedido de reembolso integrado desta conta e deste recebimento (senão `400
     * UNKNOWN_REFUND_REQUEST`, antes das regras), `FAILED` com a recusa que o `payments` prova
     * (`refundRefusalProven`: definitiva e sem devolução depois dela) e de valor até o dele (senão `422
     * REFUND_REFUSAL_NOT_PROVEN`). Vem antes do reembolsável: a forma é recusada antes do limite e da aprovação.
     */
    private fun requireManualRefundAllowed(
        original: Payment,
        pending: Money,
        amount: Money,
        proof: RefundRequestId?,
    ) {
        val refused = proof?.let { refusalProofOf(original, it) }
        val intentId = original.paymentIntentId?.let(::PaymentIntentId)
        val integrated = intentId != null && payments.intent(intentId)?.provider != PaymentProviderCode.MANUAL
        if (integrated && pending.isPositive()) throw requiresProvider()
        if (refused != null) {
            requireRefusalProven(refused, amount)
        } else if (integrated && payments.refundSupport(checkNotNull(intentId)) == RefundSupport.SUPPORTED) {
            throw requiresProvider()
        }
    }

    /** O pedido de reembolso [proof] deste recebimento; de outro, ou inexistente, `400 UNKNOWN_REFUND_REQUEST`. */
    private fun refusalProofOf(
        original: Payment,
        proof: RefundRequestId,
    ): RefundRequest =
        refundRequests.find(proof)?.takeIf { it.paymentId == original.id }
            ?: throw BillingRules.invalid(
                BillingErrorCodes.UNKNOWN_REFUND_REQUEST,
                "refundRequestId",
                "Pedido de reembolso não encontrado para este recebimento.",
            )

    /**
     * O pedido [refused] prova a recusa do provedor para [amount] somado aos reembolsos manuais já registrados desde o
     * pedido (a prova cobre só o valor recusado, em um ou mais manuais; enquanto o pedido estava em andamento nenhum
     * manual passava, então "desde o pedido" é "depois da recusa", no relógio do `billing`); senão `422
     * REFUND_REFUSAL_NOT_PROVEN`.
     */
    private fun requireRefusalProven(
        refused: RefundRequest,
        amount: Money,
    ) {
        val used = refundRequests.manualRefundedSince(refused.paymentId, refused.requestedAt)
        val proven =
            refused.status == RefundRequestState.FAILED &&
                amount + used <= refused.amount &&
                payments.refundRefusalProven(refused.refundId)
        if (!proven) {
            throw BusinessRuleException(
                BillingErrorCodes.REFUND_REFUSAL_NOT_PROVEN,
                "O pedido de reembolso informado não prova a recusa do provedor para este valor.",
            )
        }
    }

    private fun requiresProvider() =
        BusinessRuleException(
            BillingErrorCodes.REFUND_REQUIRES_PROVIDER,
            "O recebimento entrou por um provedor com devolução integrada: peça o reembolso em " +
                "`/refund-requests` ou informe a recusa do provedor em `refundRequestId`.",
        )

    /** O pagamento lido, com o cartão da venda TEF gravada (só no recebimento por cartão de uma intenção). */
    private fun PaymentRow.withCard(): PaymentView = view(cardsOf(listOf(payment))[payment.id])

    /**
     * O cartão da venda gravada de cada recebimento por cartão de uma intenção em [received], com uma chamada ao
     * `payments` para todos (E33 do M7); os outros ficam de fora.
     */
    private fun cardsOf(received: List<Payment>): Map<PaymentId, CardInfo> {
        val intents =
            received.mapNotNull { payment ->
                payment.paymentIntentId
                    ?.takeIf { payment.method in PaymentReferences.CARD_METHODS }
                    ?.let { payment.id to PaymentIntentId(it) }
            }
        if (intents.isEmpty()) return emptyMap()
        val transactions = payments.cardTransactions(intents.map { it.second })
        return intents
            .mapNotNull { (id, intent) ->
                // A venda `RECORDED` confirmou a intenção: a situação dela é `SUCCEEDED`, final.
                transactions[intent]
                    ?.firstOrNull { it.outcome == CardReportOutcome.RECORDED }
                    ?.let { id to it.cardInfo(ReceiptChargeStatus.SUCCEEDED) }
            }.toMap()
    }

    private fun record(payment: Payment) {
        audit.created(BillingAudit.PAYMENT, payment.id.value) { payment.auditState() }
        ledger.add(payment)
    }
}

/**
 * A autorização do reembolso do recebimento [id] (ação sensível `billing.payment.refund`, `billing.payments.refund`
 * com o limite `maxAmount` sobre o total [cumulative] reembolsado e em andamento): a permissão que cobre, ou a
 * aprovação de superior do [approvalToken] (`403 APPROVAL_REQUIRED` sem ela). Vale para o reembolso manual e para o
 * pedido de reembolso integrado, com a mesma ação e o mesmo recurso.
 */
internal fun Authorization.authorizeRefund(
    id: PaymentId,
    cumulative: Money,
    approvalToken: String?,
): PostingApproval? {
    val result =
        requireOrApproval(
            SensitiveAction(
                BillingAudit.REFUND_PAYMENT,
                BillingPermissions.PAYMENTS_REFUND,
                "billing.payment:$id",
                limit = LimitAmount(BillingPermissions.MAX_AMOUNT, cumulative.amount),
            ),
            approvalToken,
        )
    return (result as? SensitiveAuthorization.ByApproval)?.let { PostingApproval(it.approvalId, it.approverId) }
}

/**
 * Escuta [PaymentSucceeded] do `payments` (H1 do M3, D4 da E15 do M7), assíncrono e em transação própria, como o
 * sistema; idempotente pela intenção. Intenções de outros destinos são ignoradas; as da conta vão ao
 * [ReceiptRequestService.confirm]: a intenção com pedido de recebimento (Pix na conta) vira o pagamento no turno da H4,
 * com `INSERT … ON CONFLICT` no índice único da intenção, ou fica "a alocar"; a reentrega não muda nada. A intenção
 * cujo pagamento já está na conta sem pedido (todo recebimento manual, registrado na mesma transação que a confirmou)
 * é ignorada. Uma intenção da conta confirmada sem pedido e sem pagamento, ou com valor diferente do pedido, é
 * anomalia: o listener falha para a publicação ficar `FAILED` e visível no outbox (métrica e alerta de abandono), sem
 * registrar nada.
 */
@Component
class PaymentSucceededListener(
    private val receipts: ReceiptRequestService,
) {
    @ApplicationModuleListener
    fun on(event: PaymentSucceeded) {
        if (event.targetType != BillingPaymentIntents.FOLIO_TARGET) return
        receipts.confirm(event)
    }
}

internal fun paymentNotFound() =
    NotFoundException(BillingErrorCodes.PAYMENT_NOT_FOUND, "Pagamento não encontrado nesta conta.")

internal fun PaymentRow.view(card: CardInfo? = null) =
    PaymentView(
        payment.id,
        payment.folioId,
        payment.type,
        payment.method,
        payment.amount,
        payment.tendered,
        payment.change,
        payment.deposit,
        payment.references.nsu,
        payment.references.authorizationCode,
        payment.references.cardBrand,
        payment.references.cardLast4,
        payment.paymentIntentId,
        payment.refundOfId,
        payment.reason,
        payment.shiftId,
        payment.businessDate,
        payment.receivedAt,
        payment.receivedBy,
        payment.approval?.approvalId,
        payment.approval?.approvedBy,
        refunded,
        refunded?.let { payment.amount - it - pending },
        payment.preAuthorizationId,
        card,
    )

/**
 * Retrato da trilha de um pagamento: ids, tipo, forma, valores, depósito, turno e aprovação; sem o motivo (texto livre,
 * H10) e sem os dados da transação (só se existem).
 */
internal fun Payment.auditState(): Map<String, Any?> =
    mapOf(
        "folioId" to folioId.toString(),
        "type" to type.name,
        "method" to method.name,
        "amount" to amount.amount.toPlainString(),
        "tendered" to tendered?.amount?.toPlainString(),
        "change" to change?.amount?.toPlainString(),
        "deposit" to deposit,
        "cashierShiftId" to shiftId.toString(),
        "paymentIntentId" to paymentIntentId?.toString(),
        "refundOfId" to refundOfId?.toString(),
        "cardPreAuthorizationId" to preAuthorizationId?.toString(),
        "businessDate" to businessDate.toString(),
        "approvalId" to approval?.approvalId?.toString(),
        "approvedBy" to approval?.approvedBy?.toString(),
        "hasNsu" to (references.nsu != null),
        "hasAuthorizationCode" to (references.authorizationCode != null),
        "hasCardData" to (references.cardBrand != null || references.cardLast4 != null),
    )
