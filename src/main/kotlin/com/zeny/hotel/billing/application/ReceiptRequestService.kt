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
import com.zeny.hotel.billing.domain.CashierShift
import com.zeny.hotel.billing.domain.Folio
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.billing.domain.PaymentReferences
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.payments.CardIntentRequest
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.CardTransactionSource
import com.zeny.hotel.payments.CardTransactionView
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentIntentSummary
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PixChargeRequest
import com.zeny.hotel.payments.PixChargeView
import com.zeny.hotel.payments.TerminalOperationView
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.FieldViolationCodes
import com.zeny.hotel.shared.InvalidInputException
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
 * O cartão de um pedido de recebimento ou de um pagamento (E03 e E22 do M7): o modo, o terminal e o adquirente da venda
 * e a [verification] dela (`UNVERIFIED` enquanto reportada só pelo cliente, `PROVIDER_CONFIRMED` na venda do Smart POS
 * confirmada pela consulta ao provedor; nula antes de haver venda gravada) e a situação da intenção ([chargeStatus]).
 * O [mode] sai da intenção (o provedor `TEF` ou não), não da operação de terminal. No Smart POS, o terminal é o apelido
 * já antes da venda. **Só na leitura do pedido** e só no Smart POS com operação de terminal: a situação do envio da
 * order ([requestStatus]) e se a intenção está segura à espera da conciliação ([held]); nulos no pagamento, no TEF e
 * no pedido de recebimento de uma captura Smart POS (E04 do M7: o envio e a retenção aparecem no pedido de caução).
 * Sem NSU, autorização nem dado do cartão.
 */
data class CardInfo(
    val mode: CardMode,
    val terminalId: String?,
    val acquirer: String?,
    val verification: CardVerification?,
    val chargeStatus: ReceiptChargeStatus,
    val requestStatus: ReceiptChargeSending? = null,
    val held: Boolean? = null,
)

/**
 * O cartão da venda gravada, com a situação [chargeStatus] da intenção: a venda achada pela consulta ao provedor
 * (Smart POS) é `PROVIDER_CONFIRMED`; a reportada pelo cliente (TEF), `RECONCILED` se a conciliação a casou
 * (`reconciledAt`), senão `UNVERIFIED`.
 */
internal fun CardTransactionView.cardInfo(chargeStatus: ReceiptChargeStatus): CardInfo {
    val verification =
        when {
            source == CardTransactionSource.PROVIDER -> CardVerification.PROVIDER_CONFIRMED
            reconciledAt != null -> CardVerification.RECONCILED
            else -> CardVerification.UNVERIFIED
        }
    return CardInfo(CardMode.valueOf(mode.name), terminalId, acquirer, verification, chargeStatus)
}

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
        terminal: String? = null,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        return requestOn(folioId, method, amount, deposit, expiresInMinutes, card, terminal)
    }

    /**
     * O mesmo pedido sem conferir a permissão, para a `BillingApi` (M7 E27, D1 e D6: a caução Pix do check-in e do
     * walk-in do `frontdesk`, que já conferiu `billing.payments.receive`), na transação de quem chama, com as mesmas
     * travas (o turno aberto de quem pede antes da conta).
     */
    @Audited(BillingAudit.REQUEST_RECEIPT)
    @Transactional
    fun requestAuthorized(
        folioId: FolioId,
        method: String,
        amount: Money,
        deposit: Boolean,
        expiresInMinutes: Int?,
    ): ReceiptRequestView = requestOn(folioId, method, amount, deposit, expiresInMinutes, null, null)

    private fun requestOn(
        folioId: FolioId,
        method: String,
        amount: Money,
        deposit: Boolean,
        expiresInMinutes: Int?,
        card: CardMode?,
        terminal: String?,
    ): ReceiptRequestView {
        requireTerminalFor(card, terminal)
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
        // Cartão: a intenção TEF ou Smart POS (a validade de 1 a 60 minutos e o apelido são do `payments`, que só
        // enfileira a order); Pix: a cobrança, que só enfileira.
        val charge =
            if (card == null) payments.startPixCharge(PixChargeRequest(purpose, target, amount, validity)) else null
        val intentId =
            if (card == null) {
                checkNotNull(charge).intentId
            } else {
                startCardIntent(
                    CardIntentRequest(
                        purpose,
                        target,
                        amount,
                        PaymentsCardMode.valueOf(card.name),
                        expiresInMinutes?.let { Duration.ofMinutes(it.toLong()) },
                        terminal,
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
        // O Pix já tem a cobrança recém-pedida; o cartão lê a intenção e a operação de terminal dele.
        return receipt.view(charge, if (receipt.isCard) chargeReadsOf(listOf(receipt)) else ChargeReads(emptyMap()))
    }

    /**
     * O pedido de recebimento da captura de uma caução integrada (E04 do M7, D4): a intenção de captura [intentId] já
     * foi iniciada no `payments` por quem chama, que também trava o turno [shift] e a conta [folio] abertos e responde
     * pela permissão e pela transação. Cartão de crédito, sem depósito, no turno e em nome de [userId]; nasce
     * `AWAITING_PAYMENT` e o `PaymentSucceeded` da captura o confirma como a qualquer outro (H4 ou "a alocar").
     */
    internal fun requestCapture(
        folio: Folio,
        shift: CashierShift,
        userId: UserId,
        intentId: PaymentIntentId,
        amount: Money,
    ): ReceiptRequest {
        val receipt =
            ReceiptRequest.request(
                folio.id,
                PaymentMethod.CREDIT_CARD,
                intentId.value,
                amount,
                false,
                shift,
                userId,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        audit.created(BillingAudit.RECEIPT_REQUEST, receipt.id.value) { receipt.auditState() }
        receipts.add(receipt)
        return receipt
    }

    /**
     * A intenção de cartão no `payments`; o apelido desconhecido (`400 CARD_TERMINAL_UNKNOWN`, no campo `terminal` do
     * `payments`) sobe com o campo do corpo do pedido, `card.terminal`.
     */
    private fun startCardIntent(request: CardIntentRequest) =
        try {
            payments.startCardIntent(request)
        } catch (e: InvalidInputException) {
            throw e.withCardTerminalField()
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
                "Use PIX, ou CREDIT_CARD ou DEBIT_CARD com o subobjeto `card` (modo TEF ou SMART_POS); as outras " +
                    "formas ainda não têm cobrança integrada.",
            )
        }
        return form
    }

    /**
     * Aplica o resultado de uma venda de cartão que o terminal TEF reportou para o pedido [id] da conta [folioId] (D4
     * da E03 do M7, o contrato de duas fases): `billing.payments.receive`; o pedido tem de ser de cartão (`409
     * RECEIPT_REQUEST_NOT_CARD`) e do TEF (`409 RECEIPT_REQUEST_NOT_TEF`: o Smart POS é confirmado pela consulta ao
     * provedor, E22 do M7), sem reportar nada ao `payments`. A situação do pedido não é conferida: o `payments` decide
     * sempre, pelo terminal e o NSU, o replay (o mesmo `outcome`, mesmo com o pedido já registrado), a divergência
     * (aprovado numa intenção já final) ou o `409 CARD_REPORT_CONFLICT`. Não depende da conta nem do turno: o pagamento
     * aprovado é registrado depois, pela regra H4 (turno aberto de quem pediu e conta aberta, senão "a alocar"). Nada é
     * gravado no `billing` aqui; o `payments` grava a venda e confirma a intenção.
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
        requireCard(receipt)
        requireTef(receipt)
        audit.noChanges()
        return CardReportOutcome.valueOf(
            payments.reportCardResult(PaymentIntentId(receipt.paymentIntentId), report).name,
        )
    }

    /** Só o pedido de cartão recebe o resultado de um terminal (`409 RECEIPT_REQUEST_NOT_CARD`). */
    private fun requireCard(receipt: ReceiptRequest) {
        if (!receipt.isCard) {
            throw ConflictException(
                BillingErrorCodes.RECEIPT_REQUEST_NOT_CARD,
                "O pedido de recebimento não é de cartão: não recebe o resultado de um terminal.",
            )
        }
    }

    /** Só o pedido TEF (a intenção do provedor `TEF`, também a captura) recebe o resultado de um terminal. */
    private fun requireTef(receipt: ReceiptRequest) {
        if (cardModeOf(intentOf(receipt.paymentIntentId)) != CardMode.TEF) {
            throw ConflictException(
                BillingErrorCodes.RECEIPT_REQUEST_NOT_TEF,
                "O pedido de recebimento é do Smart POS: o resultado vem da consulta ao provedor, não do terminal.",
            )
        }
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
     * antes de tudo, vai ao [settle]; as recusas dele (valor diferente do pedido, pagamento da intenção já existente,
     * cartão sem venda gravada) falham sem registrar nada, para a publicação ficar `FAILED`.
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
        val outcome = settle(receipt, event.amount, event.succeededAt)
        check(!outcome.refused) {
            "Intenção de pagamento ${event.intentId} do pedido ${receipt.id} não registrada: ${outcome.name}"
        }
    }

    /**
     * Registra na conta a intenção [intent], já `SUCCEEDED` no `payments`, cujo pedido ainda aguarda o pagamento (M7
     * E34, D11 da E05: o `PaymentSucceeded` abandonado no outbox ou recusado pelo `billing`). Chamado pela
     * [ReceiptRecoveries], como o sistema, numa transação por intenção. Trava o pedido da intenção e segue o mesmo
     * [settle] do evento (turno da H4 ou "a alocar"), com a trilha `billing.receipt-request.recover`; o pedido que
     * já não aguarda (o evento chegou antes) não muda. As recusas não lançam nem falham: voltam a quem chamou, que as
     * aponta.
     */
    @Audited(BillingAudit.RECOVER_RECEIPT)
    @Transactional
    fun recover(intent: PaymentIntentSummary): ReceiptRecovery {
        check(intent.status == PaymentIntentStatus.SUCCEEDED) { "Intenção ${intent.id} ainda não confirmada" }
        val succeededAt = checkNotNull(intent.succeededAt) { "Intenção ${intent.id} confirmada sem instante" }
        val receipt = receipts.forUpdateByIntent(intent.id.value)
        if (receipt == null) {
            audit.noChanges()
            return ReceiptRecovery.UNCHANGED
        }
        return settle(receipt, intent.amount, succeededAt)
    }

    /**
     * O registro do pagamento confirmado da intenção do [receipt] travado, de [amount], em [succeededAt]: se o pedido
     * já não aguarda o pagamento (reentrega, já alocado ou já registrado pela busca), nada muda. As recusas são
     * conferidas antes de qualquer escrita: o valor precisa ser o do pedido, a intenção não pode ter pagamento sem o
     * pedido registrado e o cartão precisa da venda aprovada gravada. O turno é o guardado no pedido, se ainda aberto,
     * senão o turno aberto de quem pediu, ambos travados; depois a conta. Com turno e conta aberta, o `Payment` nasce
     * em nome de quem pediu, com a data operacional travada, e o pedido fica `RECORDED`; sem turno, ou com a conta
     * encerrada, o pedido fica `UNALLOCATED` ("a alocar") com o instante da confirmação, e nenhum turno fechado muda.
     */
    private fun settle(
        receipt: ReceiptRequest,
        amount: Money,
        succeededAt: Instant,
    ): ReceiptRecovery {
        val refusal =
            when {
                !receipt.awaitingPayment -> ReceiptRecovery.UNCHANGED
                amount != receipt.amount -> ReceiptRecovery.AMOUNT_MISMATCH
                ledger.existsForIntent(receipt.paymentIntentId) -> ReceiptRecovery.PAYMENT_EXISTS
                receipt.isCard && recordedSale(receipt.paymentIntentId) == null -> ReceiptRecovery.SALE_MISSING
                else -> null
            }
        if (refusal != null) {
            audit.noChanges()
            return refusal
        }
        audit.track(BillingAudit.RECEIPT_REQUEST, receipt.id.value) { receipt.auditState() }
        val confirmedAt = succeededAt.truncatedTo(ChronoUnit.MICROS)
        // A ordem das travas: pedido, turno, conta e data operacional (no carimbo).
        val shift =
            cashier.shiftForUpdate(receipt.requestedShiftId)?.takeIf { it.status == CashierShiftStatus.OPEN }
                ?: cashier.openShiftOfForUpdate(receipt.requestedBy)
        val folio = checkNotNull(store.folioForUpdate(receipt.folioId)) { "Conta ${receipt.folioId} ausente" }
        val outcome =
            if (shift == null || folio.status != FolioStatus.OPEN) {
                receipt.markUnallocated(confirmedAt)
                ReceiptRecovery.UNALLOCATED
            } else {
                val stamp = operations.stamp().copy(postedBy = receipt.requestedBy)
                val payment = record(Payment.receive(folio, draftOf(receipt), shift, receipt.paymentIntentId, stamp))
                receipt.markRecorded(payment.id, confirmedAt)
                store.markChanged(folio)
                ReceiptRecovery.RECORDED
            }
        receipts.save(receipt)
        return outcome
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
            .let { rows ->
                // Uma chamada ao `payments` por tipo de leitura pela página inteira, nunca por linha (E33 do M7).
                val reads = chargeReadsOf(rows.items)
                rows.map { it.view(reads) }
            }
    }

    /**
     * O pedido relido depois do envio da cobrança, sem conferir permissão nem conta (quem chama acabou de pedir; o
     * [ReceiptRequestCharges] só o usa com o id que recebeu). Pedido inexistente: `404 RECEIPT_REQUEST_NOT_FOUND`.
     */
    @Transactional(readOnly = true)
    fun reread(id: ReceiptRequestId): ReceiptRequestView = (receipts.find(id) ?: throw receiptRequestNotFound()).view()

    private fun ReceiptRequest.view(): ReceiptRequestView = view(chargeReadsOf(listOf(this)))

    private fun ReceiptRequest.view(reads: ChargeReads): ReceiptRequestView =
        view(if (isCard) null else reads.pix[PaymentIntentId(paymentIntentId)], reads)

    /**
     * O que o `payments` diz das cobranças de [requests]: a cobrança Pix dos pedidos Pix; a intenção, a operação de
     * terminal e as transações de cartão dos pedidos de cartão, cada uma numa chamada (E33 do M7).
     */
    private fun chargeReadsOf(requests: List<ReceiptRequest>): ChargeReads {
        val (card, pix) = requests.partition { it.isCard }
        val pixIds = pix.map { PaymentIntentId(it.paymentIntentId) }
        val cardIds = card.map { PaymentIntentId(it.paymentIntentId) }
        val pixCharges = if (pixIds.isEmpty()) emptyMap() else payments.pixCharges(pixIds)
        if (cardIds.isEmpty()) return ChargeReads(pixCharges)
        return ChargeReads(
            pixCharges,
            payments.intents(cardIds),
            payments.terminalOperations(cardIds),
            payments.cardTransactions(cardIds),
        )
    }

    /** As leituras do `payments` de uma página de pedidos, por intenção. */
    private class ChargeReads(
        val pix: Map<PaymentIntentId, PixChargeView>,
        val intents: Map<PaymentIntentId, PaymentIntentSummary> = emptyMap(),
        val operations: Map<PaymentIntentId, TerminalOperationView> = emptyMap(),
        val transactions: Map<PaymentIntentId, List<CardTransactionView>> = emptyMap(),
    )

    private fun ReceiptRequest.view(
        charge: PixChargeView?,
        reads: ChargeReads,
    ): ReceiptRequestView =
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
            if (isCard) cardOf(PaymentIntentId(paymentIntentId), reads) else null,
        )

    private fun intentOf(intentId: UUID) =
        checkNotNull(payments.intent(PaymentIntentId(intentId))) { "Intenção $intentId ausente" }

    /** O modo do cartão sai da intenção: o provedor `TEF`, ou o do Smart POS (a captura dele não tem operação). */
    private fun cardModeOf(intent: PaymentIntentSummary): CardMode =
        if (intent.provider == PaymentProviderCode.TEF) CardMode.TEF else CardMode.SMART_POS

    /**
     * O cartão do pedido: o modo (lido da intenção) e a situação da intenção sempre; o adquirente e a verificação só
     * com a venda gravada; no Smart POS com operação de terminal (não a captura), o apelido do terminal, o envio da
     * order e `held` já antes da venda.
     */
    private fun cardOf(
        intentId: PaymentIntentId,
        reads: ChargeReads,
    ): CardInfo {
        val intent = checkNotNull(reads.intents[intentId]) { "Intenção $intentId ausente" }
        val chargeStatus = ReceiptChargeStatus.valueOf(intent.status.name)
        val operation = reads.operations[intentId]
        val mode = cardModeOf(intent)
        val sale = reads.transactions[intentId]?.firstOrNull { it.outcome == PaymentsCardReportOutcome.RECORDED }
        val card = sale?.cardInfo(chargeStatus) ?: CardInfo(mode, null, null, null, chargeStatus)
        return operation?.let {
            card.copy(
                terminalId = card.terminalId ?: it.terminal,
                requestStatus = ReceiptChargeSending.valueOf(it.requestStatus.name),
                held = it.held,
            )
        } ?: card
    }

    /** Os terminais Smart POS que o cliente pode escolher (`billing.payments.receive`): os apelidos, em ordem. */
    @Transactional(readOnly = true)
    fun cardTerminals(): List<String> {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        return payments.cardTerminals().map { it.terminal }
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

private const val TERMINAL_FIELD = "card.terminal"

/**
 * O apelido do terminal é obrigatório no Smart POS e proibido no TEF (`400 VALIDATION_FAILED` em `card.terminal`);
 * [card] ausente (a forma sem cartão) não tem terminal a conferir contra o modo.
 */
internal fun requireTerminalFor(
    card: CardMode?,
    terminal: String?,
) {
    val violation =
        when {
            card == CardMode.SMART_POS && terminal == null -> {
                FieldViolation(TERMINAL_FIELD, FieldViolationCodes.REQUIRED, "Informe o terminal Smart POS.")
            }

            card != CardMode.SMART_POS && terminal != null -> {
                FieldViolation(TERMINAL_FIELD, FieldViolationCodes.INVALID_VALUE, "O terminal é só do Smart POS.")
            }

            else -> {
                return
            }
        }
    throw InvalidInputException(ErrorCodes.VALIDATION_FAILED, violation.message, listOf(violation))
}

/**
 * O apelido desconhecido (`400 CARD_TERMINAL_UNKNOWN`, no campo `terminal` do `payments`) sobe com o campo do corpo do
 * pedido, `card.terminal`; qualquer outra recusa segue como está.
 */
internal fun InvalidInputException.withCardTerminalField(): InvalidInputException {
    if (code != PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN) return this
    return InvalidInputException(code, message, violations.map { it.copy(field = "card.${it.field}") }, this)
}

internal fun receiptRequestNotFound() =
    NotFoundException(BillingErrorCodes.RECEIPT_REQUEST_NOT_FOUND, "Pedido de recebimento não encontrado nesta conta.")
