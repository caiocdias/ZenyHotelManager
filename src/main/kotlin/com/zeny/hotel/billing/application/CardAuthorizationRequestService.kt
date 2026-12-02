package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.BillingErrorCodes
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.CardReportOutcome
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.domain.CardAuthorizationRequest
import com.zeny.hotel.billing.domain.PaymentDraft
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.CursorPage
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
import com.zeny.hotel.payments.CardAuthorizationRequest as PaymentsCardAuthorizationRequest
import com.zeny.hotel.payments.CardMode as PaymentsCardMode

/**
 * Um pedido de caução integrada lido: o vínculo do `billing` com a situação, a validade, o capturado, o liberado e o
 * cartão lidos do `payments` ([authorizationId] é interno: nunca vai à resposta). No Smart POS, [requestStatus], [held]
 * e [releaseStatus] vêm da linha do terminal; nulos no TEF. [captureReceiptRequestId] é o pedido de recebimento da
 * captura mais recente (nulo até haver captura). O `toString` não mostra NSU nem autorização.
 */
data class CardAuthorizationRequestView(
    val id: CardAuthorizationRequestId,
    val folioId: FolioId,
    val authorizationId: UUID,
    val amount: Money,
    val status: CardAuthorizationRequestStatus,
    val mode: CardMode,
    val terminal: String?,
    val reportExpiresAt: Instant,
    val validUntil: Instant?,
    val capturedAmount: Money,
    val releasedAmount: Money,
    val captureReceiptRequestId: ReceiptRequestId?,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val requestStatus: ReceiptChargeSending?,
    val held: Boolean?,
    val releaseStatus: ReceiptChargeSending?,
    val requestedBy: UserId,
    val requestedAt: Instant,
) {
    override fun toString(): String = "CardAuthorizationRequestView(id=$id, status=$status)"
}

/**
 * Pedido de caução por cartão integrada na conta (E04 do M7, D1 e D2). **Pedir** (`billing.payments.receive`,
 * [request], transacional) trava a conta aberta (`409 FOLIO_CLOSED`), inicia a pré-autorização no `payments`
 * (`startCardAuthorization`, que só enfileira: nada sai para o provedor aqui) e grava o vínculo; não exige turno de
 * caixa (como a caução manual). O envio da order do Smart POS é do [CardAuthorizationRequestSending], depois que a
 * transação retorna. **Ler** (`billing.folios.read`): o pedido de outra conta é `404`.
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions") // as portas do pedido; um passo por caso de uso
class CardAuthorizationRequestService(
    private val store: BillingStore,
    private val requests: CardAuthorizationRequestStore,
    private val receipts: ReceiptRequestStore,
    private val receiptRequests: ReceiptRequestService,
    private val cashier: CashierStore,
    private val payments: PaymentsApi,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditContext,
    private val clock: Clock,
) {
    /**
     * Pede a caução de [amount] na conta [folioId], pelo [card] (o [terminal] é o apelido do Smart POS: obrigatório
     * nele e proibido no TEF, `400 VALIDATION_FAILED` em `card.terminal`), com a janela do reporte de
     * [expiresInMinutes] (de 1 a 60; padrão a do modo). As recusas do `payments` passam como estão.
     */
    @Audited(BillingAudit.CREATE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun request(
        folioId: FolioId,
        amount: Money,
        card: CardMode,
        terminal: String?,
        expiresInMinutes: Int?,
    ): CardAuthorizationRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        return requestOn(folioId, amount, card, terminal, expiresInMinutes)
    }

    /**
     * O mesmo pedido sem conferir a permissão, para a `BillingApi` (M7 E27, D1 e D6: a caução do check-in e do walk-in
     * do `frontdesk`, que já conferiu `billing.payments.receive`), na transação de quem chama.
     */
    @Audited(BillingAudit.CREATE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun requestAuthorized(
        folioId: FolioId,
        amount: Money,
        card: CardMode,
        terminal: String?,
        expiresInMinutes: Int?,
    ): CardAuthorizationRequestView = requestOn(folioId, amount, card, terminal, expiresInMinutes)

    private fun requestOn(
        folioId: FolioId,
        amount: Money,
        card: CardMode,
        terminal: String?,
        expiresInMinutes: Int?,
    ): CardAuthorizationRequestView {
        requireTerminalFor(card, terminal)
        PaymentDraft.requireAmount("amount", amount)
        val userId = currentActor.current().userId
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val started =
            startAuthorization(
                PaymentsCardAuthorizationRequest(
                    BillingPreAuthorizationIntents.FOLIO_PRE_AUTHORIZATION,
                    PaymentTarget(BillingPaymentIntents.FOLIO_TARGET, folio.id.value),
                    amount,
                    PaymentsCardMode.valueOf(card.name),
                    expiresInMinutes?.let { Duration.ofMinutes(it.toLong()) },
                    terminal,
                ),
            )
        val created =
            CardAuthorizationRequest.request(
                folio.id,
                started.id.value,
                amount,
                userId,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        audit.created(BillingAudit.CARD_AUTHORIZATION_REQUEST, created.id.value) { created.auditState() }
        requests.add(created)
        return created.view()
    }

    /** O apelido desconhecido sobe com o campo do corpo, `card.terminal`. */
    private fun startAuthorization(request: PaymentsCardAuthorizationRequest): CardAuthorizationView =
        try {
            payments.startCardAuthorization(request)
        } catch (e: InvalidInputException) {
            throw e.withCardTerminalField()
        }

    /**
     * Captura [amount] da caução [id] da conta [folioId] (D4): `billing.payments.receive`; na ordem das travas dos
     * pagamentos, o turno aberto de quem captura (`422 CASHIER_SHIFT_REQUIRED`), a conta aberta (`409 FOLIO_CLOSED`)
     * e o pedido de caução da conta (`404`). Inicia a captura no `payments` (que só enfileira; as recusas passam como
     * estão e nada é gravado) e grava o pedido de recebimento de cartão dela, `AWAITING_PAYMENT`; o pagamento nasce só
     * quando o `PaymentSucceeded` da captura chega (H4 ou "a alocar"), uma vez só. No Smart POS, o envio da captura é
     * do [CardAuthorizationRequestSending], depois da transação.
     */
    @Audited(BillingAudit.CAPTURE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun capture(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
        amount: Money,
    ): ReceiptRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        return captureOn(folioId, id, amount)
    }

    /**
     * A mesma captura sem conferir a permissão, para o acerto da caução antes do check-out (M7 E27, D2 e D6: o
     * `frontdesk` já conferiu `billing.payments.receive`), na transação de quem chama.
     */
    @Audited(BillingAudit.CAPTURE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun captureAuthorized(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
        amount: Money,
    ): ReceiptRequestView = captureOn(folioId, id, amount)

    private fun captureOn(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
        amount: Money,
    ): ReceiptRequestView {
        PaymentDraft.requireAmount("amount", amount)
        val userId = currentActor.current().userId
        val shift = cashier.requireOpenShiftOf(userId)
        val folio = store.folioForUpdate(folioId) ?: throw folioNotFound()
        folio.requireOpen()
        val row = requests.find(id)?.takeIf { it.folioId == folioId } ?: throw cardAuthorizationRequestNotFound()
        val intent =
            payments.startCardCapture(
                CardAuthorizationId(row.cardAuthorizationId),
                amount,
                BillingPreAuthorizationIntents.FOLIO_CAPTURE,
            )
        val receipt = receiptRequests.requestCapture(folio, shift, userId, intent.intentId, amount)
        return receiptRequests.reread(receipt.id)
    }

    /**
     * Aplica o [report] da pré-autorização que o terminal TEF fez para o pedido [id] da conta [folioId] (D3, o contrato
     * de duas fases): `billing.payments.receive`; o pedido tem de ser do TEF (`409
     * CARD_AUTHORIZATION_REQUEST_NOT_TEF`: o Smart POS é aprovado pela consulta ao provedor), sem reportar nada ao
     * `payments`. Não confere a conta aberta nem o turno (o terminal já agiu); o `payments` decide o replay, a
     * divergência e o `409 CARD_REPORT_CONFLICT`. Nada é gravado no `billing`.
     */
    @Audited(BillingAudit.REPORT_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun reportAuthorization(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
        report: CardReport,
    ): CardReportOutcome {
        val authorizationId = tefAuthorizationOf(folioId, id)
        audit.noChanges()
        return CardReportOutcome.valueOf(payments.reportCardAuthorizationResult(authorizationId, report).name)
    }

    /**
     * Libera, sem captura, a caução [id] da conta [folioId] no Smart POS (D5): `billing.payments.receive`, sem turno e
     * válido com a conta encerrada (como a caução manual). Pede a liberação ao `payments`, que só enfileira o
     * cancelamento da order (o envio é do [CardAuthorizationRequestSending], depois da transação) e só a verificação
     * pela consulta passa a pré-autorização a `RELEASED`. No TEF o `payments` recusa (`422
     * CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`: o TEF usa [reportRelease]); as demais recusas passam como estão.
     */
    @Audited(BillingAudit.RELEASE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun release(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
    ): CardAuthorizationRequestView {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        return releaseOn(folioId, id)
    }

    /**
     * A mesma liberação sem conferir a permissão, para o acerto da caução antes do check-out (M7 E27, D2 e D6: o
     * `frontdesk` já conferiu `billing.payments.receive`), na transação de quem chama.
     */
    @Audited(BillingAudit.RELEASE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun releaseAuthorized(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
    ): CardAuthorizationRequestView = releaseOn(folioId, id)

    private fun releaseOn(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
    ): CardAuthorizationRequestView {
        val row = requests.find(id)?.takeIf { it.folioId == folioId } ?: throw cardAuthorizationRequestNotFound()
        payments.releaseCardAuthorization(CardAuthorizationId(row.cardAuthorizationId))
        audit.noChanges()
        return row.view()
    }

    /**
     * Aplica o [report] da liberação que o terminal TEF fez para o pedido [id] da conta [folioId] (D3), como
     * [reportAuthorization]: o terminal já liberou, então `DISCREPANCY` é "nada a desfazer".
     */
    @Audited(BillingAudit.REPORT_RELEASE_CARD_AUTHORIZATION_REQUEST)
    @Transactional
    fun reportRelease(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
        report: CardReport,
    ): CardReportOutcome {
        val authorizationId = tefAuthorizationOf(folioId, id)
        audit.noChanges()
        return CardReportOutcome.valueOf(payments.reportCardAuthorizationRelease(authorizationId, report).name)
    }

    /** A pré-autorização do pedido [id] da conta [folioId], só do TEF (`404` de outra conta, `409` no Smart POS). */
    private fun tefAuthorizationOf(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
    ): CardAuthorizationId {
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val row = requests.find(id)?.takeIf { it.folioId == folioId } ?: throw cardAuthorizationRequestNotFound()
        val authorizationId = CardAuthorizationId(row.cardAuthorizationId)
        val read =
            checkNotNull(
                payments.cardAuthorization(authorizationId),
            ) { "Pré-autorização ${row.cardAuthorizationId} ausente" }
        if (read.mode != PaymentsCardMode.TEF) {
            throw ConflictException(
                BillingErrorCodes.CARD_AUTHORIZATION_REQUEST_NOT_TEF,
                "O pedido de caução é do Smart POS: o resultado vem da consulta ao provedor, não do terminal.",
            )
        }
        return authorizationId
    }

    @Transactional(readOnly = true)
    fun get(
        folioId: FolioId,
        id: CardAuthorizationRequestId,
    ): CardAuthorizationRequestView {
        authorization.require(BillingPermissions.FOLIOS_READ)
        return (requests.find(id)?.takeIf { it.folioId == folioId } ?: throw cardAuthorizationRequestNotFound()).view()
    }

    @Transactional(readOnly = true)
    fun list(
        folioId: FolioId,
        page: PageParams,
    ): CursorPage<CardAuthorizationRequestView> {
        authorization.require(BillingPermissions.FOLIOS_READ)
        store.folio(folioId) ?: throw folioNotFound()
        val rows = requests.page(folioId, page.decodedCursor()?.uuid(0), page.limit + 1)
        return CursorPage
            .fromRows(rows, page.limit) { PageCursor.of(it.id.toString()) }
            .map { it.view() }
    }

    /**
     * O pedido relido depois do envio da order, sem conferir permissão nem conta (quem chama acabou de pedir; o
     * [CardAuthorizationRequestSending] só o usa com o id que recebeu).
     */
    @Transactional(readOnly = true)
    fun reread(id: CardAuthorizationRequestId): CardAuthorizationRequestView =
        (requests.find(id) ?: throw cardAuthorizationRequestNotFound()).view()

    private fun CardAuthorizationRequest.view(): CardAuthorizationRequestView {
        val id = CardAuthorizationId(cardAuthorizationId)
        val read = checkNotNull(payments.cardAuthorization(id)) { "Pré-autorização $cardAuthorizationId ausente" }
        val mode = CardMode.valueOf(read.mode.name)
        val operation = if (mode == CardMode.SMART_POS) payments.cardAuthorizationTerminal(id) else null
        return CardAuthorizationRequestView(
            this.id,
            folioId,
            cardAuthorizationId,
            amount,
            CardAuthorizationRequestStatus.valueOf(read.status.name),
            mode,
            operation?.terminal ?: read.terminalId,
            read.reportExpiresAt,
            read.validUntil,
            read.capturedAmount,
            read.releasedAmount,
            read.captureIntentId?.let { receipts.findByIntent(it.value)?.id },
            read.acquirer,
            read.nsu,
            read.authorizationCode,
            read.brand,
            read.last4,
            operation?.let { ReceiptChargeSending.valueOf(it.requestStatus.name) },
            operation?.held,
            operation?.releaseStatus?.let { ReceiptChargeSending.valueOf(it.name) },
            requestedBy,
            requestedAt,
        )
    }
}

internal fun cardAuthorizationRequestNotFound() =
    NotFoundException(
        BillingErrorCodes.CARD_AUTHORIZATION_REQUEST_NOT_FOUND,
        "Pedido de caução integrada não encontrado nesta conta.",
    )
