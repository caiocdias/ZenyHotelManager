package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.CardReportOutcome
import com.zeny.hotel.billing.CardVerification
import com.zeny.hotel.billing.CashierShiftStatus
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.FolioStatus
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.PaymentReferences
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.payments.CardIntentRequest
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PixChargeRequest
import com.zeny.hotel.payments.PixChargeView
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
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import com.zeny.hotel.payments.CardMode as PaymentsCardMode
import com.zeny.hotel.payments.CardReportOutcome as PaymentsCardReportOutcome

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
    val card: CardInfo? = null,
)

/**
 * O cartão de um pedido de recebimento ou de um pagamento (E03 do M7): o modo, o terminal e o adquirente da venda
 * reportada e a [verification] dela (`UNVERIFIED` enquanto reportada só pelo cliente; nula antes de haver venda
 * gravada). Sem NSU, autorização nem dado do cartão.
 */
data class CardInfo(
    val mode: CardMode,
    val terminalId: String?,
    val acquirer: String?,
    val verification: CardVerification?,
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
 * pagamento só existe confirmado (RN-03). **Confirmar** ([confirm], pelo `PaymentSucceeded`) registra o pagamento no
 * turno da H4 ou deixa o pedido "a alocar"; **alocar** ([allocate]) o registra no turno aberto de quem aloca. Todo
 * caminho trava na mesma ordem: pedido, turno, conta e data operacional. **Ler** exige `billing.folios.read`; o pedido
 * de outra conta é `404`.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do pedido; um passo por caso de uso
class ReceiptRequestService(
    private val store: BillingStore,
    private val receipts: ReceiptRequestStore,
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
        card: CardMode? = null,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val form = requestedForm(method, card)
        PaymentDraft.requireAmount("amount", amount)
        val validity = Duration.ofMinutes((expiresInMinutes ?: DEFAULT_EXPIRES_IN_MINUTES).toLong())
        val userId = currentActor.current().userId
        // O turno antes da conta (a ordem das travas): um fechamento simultâneo espera o pedido.
        val shift = cashier.requireOpenShiftOf(userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val purpose = if (deposit) BillingPaymentIntents.FOLIO_DEPOSIT else BillingPaymentIntents.FOLIO_PAYMENT
        val target = PaymentTarget(BillingPaymentIntents.FOLIO_TARGET, folio.id.value)
        // Cartão: a intenção TEF (a validade de 1 a 60 minutos é do `payments`); Pix: a cobrança, que só enfileira.
        val charge =
            if (card == null) payments.startPixCharge(PixChargeRequest(purpose, target, amount, validity)) else null
        val intentId =
            if (card == null) {
                checkNotNull(charge).intentId
            } else {
                payments
                    .startCardIntent(
                        CardIntentRequest(
                            purpose,
                            target,
                            amount,
                            PaymentsCardMode.valueOf(card.name),
                            expiresInMinutes?.let { Duration.ofMinutes(it.toLong()) },
                        ),
                    ).intentId
            }
        val receipt =
            ReceiptRequest.request(
                folio.id,
                form,
                intentId.value,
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

    /**
     * A forma do pedido: `PIX` sem `card`, ou `CREDIT_CARD`/`DEBIT_CARD` com `card`; qualquer outra combinação é
     * `422 RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`.
     */
    private fun requestedForm(
        method: String,
        card: CardMode?,
    ): PaymentMethod {
        val form = PaymentMethod.entries.firstOrNull { it.name == method }
        val supported =
            (form == PaymentMethod.PIX && card == null) || (form in PaymentReferences.CARD_METHODS && card != null)
        if (!supported || form == null) {
            throw BusinessRuleException(
                BillingErrorCodes.RECEIPT_REQUEST_METHOD_NOT_SUPPORTED,
                "Use PIX, ou CREDIT_CARD ou DEBIT_CARD com o subobjeto `card` (modo TEF); as outras formas ainda " +
                    "não têm cobrança integrada.",
            )
        }
        return form
    }

    /**
     * Aplica o resultado de uma venda de cartão que o terminal TEF reportou para o pedido [id] da conta [folioId] (D4
     * da E03 do M7, o contrato de duas fases): `billing.payments.receive`; o pedido tem de ser de cartão (`409
     * RECEIPT_REQUEST_NOT_CARD`) e aguardar o pagamento (`409 RECEIPT_REQUEST_NOT_AWAITING`). Não depende da conta nem
     * do turno: o pagamento aprovado é registrado depois, pela regra H4 (turno aberto de quem pediu e conta aberta,
     * senão "a alocar"). Nada é gravado no `billing` aqui; o `payments` grava a venda e confirma a intenção.
     */
    @Audited(BillingAudit.REPORT_CARD_RESULT)
    @Transactional
    fun reportCardResult(
        folioId: FolioId,
        id: ReceiptRequestId,
        report: CardReport,
    ): CardReportOutcome {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val receipt = receipts.find(id)?.takeIf { it.folioId == folioId } ?: throw receiptRequestNotFound()
        requireAwaitingCard(receipt)
        audit.noChanges()
        return CardReportOutcome.valueOf(
            payments.reportCardResult(PaymentIntentId(receipt.paymentIntentId), report).name,
        )
    }

    private fun requireAwaitingCard(receipt: ReceiptRequest) {
        val refusal =
            when {
                !receipt.isCard -> {
                    BillingErrorCodes.RECEIPT_REQUEST_NOT_CARD to
                        "O pedido de recebimento não é de cartão: não recebe o resultado de um terminal."
                }

                !receipt.awaitingPayment -> {
                    BillingErrorCodes.RECEIPT_REQUEST_NOT_AWAITING to
                        "O pedido de recebimento já não aguarda o pagamento."
                }

                else -> {
                    return
                }
            }
        throw ConflictException(refusal.first, refusal.second)
    }

    /** O recebimento do pedido: no cartão, com as referências da venda aprovada que o `payments` gravou. */
    private fun draftOf(receipt: ReceiptRequest): PaymentDraft {
        if (!receipt.isCard) return receipt.draft()
        val sale =
            checkNotNull(recordedSale(receipt.paymentIntentId)) {
                "Pedido ${receipt.id} de cartão confirmado sem venda aprovada gravada"
            }
        return receipt.draft(PaymentReferences(sale.nsu, sale.authorizationCode, sale.brand, sale.last4))
    }

    private fun recordedSale(intentId: UUID) =
        payments
            .cardTransactions(PaymentIntentId(intentId))
            .firstOrNull { it.outcome == PaymentsCardReportOutcome.RECORDED }

    /**
     * Registra o pagamento confirmado pelo [event] (D4, H4; chamado pelo [PaymentSucceededListener], na transação dele,
     * como o sistema). Sem pedido da intenção: o recebimento manual, já registrado na transação que o confirmou, é
     * ignorado; sem pagamento, é anomalia e falha (a publicação fica `FAILED`, visível no outbox). Com pedido, travado
     * antes de tudo: se já não aguarda o pagamento (reentrega, ou já alocado), nada muda; o valor do evento precisa
     * ser o do pedido (diferente, falha sem registrar). O turno é o guardado no pedido, se ainda aberto, senão o turno
     * aberto de quem pediu, ambos travados; depois a conta. Com turno e conta aberta, o `Payment` nasce em nome de
     * quem pediu, com a data operacional travada, e o pedido fica `RECORDED`; sem turno, ou com a conta encerrada, o
     * pedido fica `UNALLOCATED` ("a alocar") com o instante da confirmação, e nenhum turno fechado muda.
     */
    @Audited(BillingAudit.CONFIRM_RECEIPT)
    @Transactional
    fun confirm(event: PaymentSucceeded) {
        val receipt = receipts.forUpdateByIntent(event.intentId)
        if (receipt == null) {
            check(ledger.existsForIntent(event.intentId)) {
                "Intenção de pagamento ${event.intentId} confirmada sem pagamento nem pedido de recebimento na conta " +
                    "${event.targetId}"
            }
            audit.noChanges()
            return
        }
        if (!receipt.awaitingPayment) {
            audit.noChanges()
            return
        }
        check(event.amount == receipt.amount) {
            "Intenção de pagamento ${event.intentId} confirmada com valor diferente do pedido ${receipt.id}"
        }
        audit.track(BillingAudit.RECEIPT_REQUEST, receipt.id.value) { receipt.auditState() }
        val confirmedAt = event.succeededAt.truncatedTo(ChronoUnit.MICROS)
        // A ordem das travas: pedido, turno, conta e data operacional (no carimbo).
        val shift =
            cashier.shiftForUpdate(receipt.requestedShiftId)?.takeIf { it.status == CashierShiftStatus.OPEN }
                ?: cashier.openShiftOfForUpdate(receipt.requestedBy)
        val folio = checkNotNull(store.folioForUpdate(receipt.folioId)) { "Conta ${receipt.folioId} ausente" }
        if (shift == null || folio.status != FolioStatus.OPEN) {
            receipt.markUnallocated(confirmedAt)
        } else {
            val stamp = operations.stamp().copy(postedBy = receipt.requestedBy)
            val payment = record(Payment.receive(folio, draftOf(receipt), shift, receipt.paymentIntentId, stamp))
            receipt.markRecorded(payment.id, confirmedAt)
            store.markChanged(folio)
        }
        receipts.save(receipt)
    }

    /**
     * Aloca o pagamento "a alocar" do pedido [id] (D5): `billing.payments.receive`; o pedido travado, só
     * `UNALLOCATED` (`409 RECEIPT_REQUEST_NOT_UNALLOCATED`); o turno aberto de quem aloca travado (`422
     * CASHIER_SHIFT_REQUIRED`) e a conta aberta travada (`409 FOLIO_CLOSED`). O `Payment` nasce no turno e em nome de
     * quem aloca, com a data operacional corrente, e o pedido fica `RECORDED`.
     */
    @Audited(BillingAudit.ALLOCATE_RECEIPT)
    @Transactional
    fun allocate(
        folioId: FolioId,
        id: ReceiptRequestId,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val receipt = receipts.forUpdate(id)?.takeIf { it.folioId == folioId } ?: throw receiptRequestNotFound()
        receipt.requireUnallocated()
        audit.track(BillingAudit.RECEIPT_REQUEST, receipt.id.value) { receipt.auditState() }
        val shift = cashier.requireOpenShiftOf(currentActor.current().userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val payment =
            record(Payment.receive(folio, draftOf(receipt), shift, receipt.paymentIntentId, operations.stamp()))
        receipt.markAllocated(payment.id)
        receipts.save(receipt)
        store.markChanged(folio)
        return receipt.view()
    }

    /**
     * Grava o recebimento da intenção do pedido. Se a intenção já tinha pagamento sem o pedido estar registrado, é
     * anomalia: falha sem marcar o pedido.
     */
    private fun record(payment: Payment): Payment {
        audit.created(BillingAudit.PAYMENT, payment.id.value) { payment.auditState() }
        check(ledger.addIfAbsent(payment)) {
            "Intenção de pagamento ${payment.paymentIntentId} já tem pagamento sem o pedido de recebimento registrado"
        }
        return payment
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

    private fun ReceiptRequest.view(): ReceiptRequestView =
        view(if (isCard) null else payments.pixCharge(PaymentIntentId(paymentIntentId)))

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
            if (isCard) cardOf(paymentIntentId) else null,
        )

    /** O cartão do pedido: o modo sempre; o terminal, o adquirente e a verificação só com a venda gravada. */
    private fun cardOf(intentId: UUID): CardInfo {
        val sale = recordedSale(intentId) ?: return CardInfo(CardMode.TEF, null, null, null)
        return CardInfo(CardMode.valueOf(sale.mode.name), sale.terminalId, sale.acquirer, CardVerification.UNVERIFIED)
    }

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
