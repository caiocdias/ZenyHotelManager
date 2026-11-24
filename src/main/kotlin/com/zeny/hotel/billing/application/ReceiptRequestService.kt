package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PixChargeRequest
import com.zeny.hotel.payments.PixChargeView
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
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Um pedido de recebimento lido, com a cobrança Pix dele ([pix], nula se a forma não é Pix). O copia-e-cola só vem
 * com a intenção `PENDING` e não segurada por divergência (a cobrança paga, vencida, recusada ou segurada não é mais
 * pagável); o `toString` não o mostra.
 */
data class ReceiptRequestView(
    val id: ReceiptRequestId,
    val folioId: FolioId,
    val method: PaymentMethod,
    val amount: Money,
    val deposit: Boolean,
    val status: ReceiptRequestStatus,
    val requestedBy: UserId,
    val requestedAt: Instant,
    val confirmedAt: Instant?,
    val paymentId: PaymentId?,
    val paymentIntentId: UUID,
    val pix: ReceiptRequestPix?,
)

/** A cobrança Pix de um pedido de recebimento, como o `billing` a mostra. O `toString` não mostra o copia-e-cola. */
data class ReceiptRequestPix(
    val txid: String,
    val copyAndPaste: String?,
    val expiresAt: Instant,
    val chargeStatus: ReceiptChargeStatus,
    val sending: ReceiptChargeSending,
    val held: Boolean,
) {
    override fun toString(): String = "ReceiptRequestPix(chargeStatus=$chargeStatus, held=$held)"
}

/**
 * Pedido de recebimento Pix na conta (E15 do M7, D1 a D3). **Pedir** (`billing.payments.receive`,
 * [ReceiptRequestService.request], transacional) confere a forma (só `PIX`), o valor e a validade, trava o turno aberto
 * do próprio usuário (`422 CASHIER_SHIFT_REQUIRED`) e depois a conta aberta (`409 FOLIO_CLOSED`: a ordem das travas),
 * inicia a cobrança no `payments` (`startPixCharge`, que só enfileira: nada sai para o provedor aqui) e grava o pedido;
 * o envio ao provedor é do [ReceiptRequestCharges], depois que a transação retorna. Nenhum `billing.payment` nasce: o
 * pagamento só existe confirmado (RN-03). **Ler** exige `billing.folios.read`; o pedido de outra conta é `404`.
 */
@Service
@Suppress("LongParameterList") // as portas do pedido
class ReceiptRequestService(
    private val store: BillingStore,
    private val receipts: ReceiptRequestStore,
    private val cashier: CashierStore,
    private val payments: PaymentsApi,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede o recebimento Pix de [amount] na conta [folioId] (`deposit` marca o sinal), com a cobrança válida por
     * [expiresInMinutes] (de 1 a 10080; padrão 30). Devolve o pedido com a cobrança pendente, sem copia-e-cola.
     */
    @Audited(BillingAudit.REQUEST_RECEIPT)
    @Transactional
    fun request(
        folioId: FolioId,
        method: String,
        amount: Money,
        deposit: Boolean,
        expiresInMinutes: Int?,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        if (method != PaymentMethod.PIX.name) {
            throw BusinessRuleException(
                BillingErrorCodes.RECEIPT_REQUEST_METHOD_NOT_SUPPORTED,
                "Esta forma de pagamento ainda não tem cobrança integrada; use PIX.",
            )
        }
        PaymentDraft.requireAmount("amount", amount)
        val validity = Duration.ofMinutes((expiresInMinutes ?: DEFAULT_EXPIRES_IN_MINUTES).toLong())
        val userId = currentActor.current().userId
        // O turno antes da conta (a ordem das travas): um fechamento simultâneo espera o pedido.
        val shift = cashier.requireOpenShiftOf(userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val charge =
            payments.startPixCharge(
                PixChargeRequest(
                    if (deposit) BillingPaymentIntents.FOLIO_DEPOSIT else BillingPaymentIntents.FOLIO_PAYMENT,
                    PaymentTarget(BillingPaymentIntents.FOLIO_TARGET, folio.id.value),
                    amount,
                    validity,
                ),
            )
        val receipt =
            ReceiptRequest.request(
                folio.id,
                PaymentMethod.PIX,
                charge.intentId.value,
                amount,
                deposit,
                shift,
                userId,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        audit.created(BillingAudit.RECEIPT_REQUEST, receipt.id.value) { receipt.auditState() }
        receipts.add(receipt)
        return receipt.view(charge)
    }

    @Transactional(readOnly = true)
    fun get(
        folioId: FolioId,
        id: ReceiptRequestId,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        return (receipts.find(id)?.takeIf { it.folioId == folioId } ?: throw receiptRequestNotFound()).view()
    }

    @Transactional(readOnly = true)
    fun list(
        folioId: FolioId,
        status: ReceiptRequestStatus?,
        page: PageParams,
    ): CursorPage<ReceiptRequestView> {
        authorization.require(BillingPermissions.FOLIOS_READ)
        store.folio(folioId) ?: throw folioNotFound()
        val rows = receipts.page(folioId, status, page.decodedCursor()?.uuid(0), page.limit + 1)
        return CursorPage
            .fromRows(rows, page.limit) { PageCursor.of(it.id.toString()) }
            .map { it.view() }
    }

    /**
     * O pedido relido depois do envio da cobrança, sem conferir permissão nem conta (quem chama acabou de pedir; o
     * [ReceiptRequestCharges] só o usa com o id que recebeu). Pedido inexistente: `404 RECEIPT_REQUEST_NOT_FOUND`.
     */
    @Transactional(readOnly = true)
    fun reread(id: ReceiptRequestId): ReceiptRequestView = (receipts.find(id) ?: throw receiptRequestNotFound()).view()

    private fun ReceiptRequest.view(): ReceiptRequestView = view(payments.pixCharge(PaymentIntentId(paymentIntentId)))

    private fun ReceiptRequest.view(charge: PixChargeView?): ReceiptRequestView =
        ReceiptRequestView(
            id,
            folioId,
            method,
            amount,
            deposit,
            status,
            requestedBy,
            requestedAt,
            confirmedAt,
            paymentId,
            paymentIntentId,
            charge?.let(::pixOf),
        )

    /** A cobrança sem o copia-e-cola se ela já não é pagável (paga, vencida, recusada ou segurada). */
    private fun pixOf(charge: PixChargeView): ReceiptRequestPix =
        ReceiptRequestPix(
            charge.txid,
            charge.copyAndPaste.takeIf { charge.status == PaymentIntentStatus.PENDING && !charge.held },
            charge.expiresAt,
            ReceiptChargeStatus.valueOf(charge.status.name),
            ReceiptChargeSending.valueOf(charge.requestStatus.name),
            charge.held,
        )

    private companion object {
        const val DEFAULT_EXPIRES_IN_MINUTES = 30
    }
}

internal fun receiptRequestNotFound() =
    NotFoundException(BillingErrorCodes.RECEIPT_REQUEST_NOT_FOUND, "Pedido de recebimento não encontrado nesta conta.")
