package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.CardPreAuthorizationId
import com.zeny.hotel.billing.CashierShiftId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.domain.CardAuthorizationRequest
import com.zeny.hotel.billing.domain.CardPreAuthorization
import com.zeny.hotel.billing.domain.Payment
import com.zeny.hotel.billing.domain.PreAuthorizationRelease
import com.zeny.hotel.billing.domain.ReceiptRequest
import com.zeny.hotel.billing.domain.RefundRequest
import com.zeny.hotel.shared.Money
import java.time.Instant
import java.util.UUID

/** Os pagamentos e reembolsos, só inseridos e lidos (RN-03, M3 E08). */
interface PaymentLedger {
    fun add(payment: Payment)

    /**
     * Grava o recebimento de uma intenção de pagamento só se a intenção ainda não tem um (`payment_intent_uk`, com
     * `ON CONFLICT … DO NOTHING`); `false` se já tinha, e nada é gravado.
     */
    fun addIfAbsent(payment: Payment): Boolean

    fun payment(id: PaymentId): Payment?

    /** Os reembolsos do recebimento, em ordem de registro. */
    fun refundsOf(id: PaymentId): List<Payment>

    /** Se algum recebimento já nasceu da intenção de pagamento (o listener de `PaymentSucceeded` a ignora). */
    fun existsForIntent(intentId: UUID): Boolean

    /** Os pagamentos e reembolsos da conta em ordem de registro, depois da posição, com o total reembolsado. */
    fun page(
        folioId: FolioId,
        after: Pair<Instant, UUID>?,
        limit: Int,
    ): List<PaymentRow>

    fun row(id: PaymentId): PaymentRow?

    /**
     * O que o turno recebeu por forma de pagamento: os recebimentos menos os reembolsos registrados nele (só as formas
     * com algum registro).
     */
    fun shiftTotals(shiftId: CashierShiftId): Map<PaymentMethod, Money>

    /**
     * O total líquido dos depósitos de cada conta (M4 E09): os recebimentos com `deposit` menos os reembolsos de um
     * recebimento com `deposit` (só as contas com algum registro).
     */
    fun netDeposits(folioIds: Collection<FolioId>): Map<FolioId, Money>
}

/**
 * Um pagamento com o total já reembolsado dele (só no recebimento; nulo no reembolso) e o total dos pedidos de
 * reembolso integrado em andamento ([pending]: `AWAITING_REFUND` e `UNALLOCATED`; zero no reembolso).
 */
data class PaymentRow(
    val payment: Payment,
    val refunded: Money?,
    val pending: Money,
)

/**
 * As cauções (M3 E09): a linha mutável de cada uma (situação e capturado), lida e travada, e a liberação, só inserida.
 * As capturas ficam em `billing.payment` ([PaymentLedger]).
 */
interface CardPreAuthorizationStore {
    fun add(preAuthorization: CardPreAuthorization)

    /** A caução com a linha travada (`SELECT … FOR UPDATE`): capturas e liberação da caução se enfileiram. */
    fun forUpdate(id: CardPreAuthorizationId): CardPreAuthorization?

    /** Grava a situação, o capturado e a versão nova (a versão gravada precisa ser a anterior a esta). */
    fun update(preAuthorization: CardPreAuthorization)

    fun addRelease(release: PreAuthorizationRelease)

    /**
     * As cauções da conta ainda capturáveis pela situação guardada (`ACTIVE`, `PARTIALLY_CAPTURED`; as vencidas
     * também, que só a leitura reconhece), em ordem de registro: o encerramento da conta confere (M3 E10).
     */
    fun unsettledOf(folioId: FolioId): List<CardPreAuthorization>

    /** A caução com a liberação e as capturas; `null` se não existe. */
    fun row(id: CardPreAuthorizationId): CardPreAuthorizationRow?

    /** As cauções da conta em ordem de registro (id UUIDv7), depois de [afterId]. */
    fun page(
        folioId: FolioId,
        afterId: UUID?,
        limit: Int,
    ): List<CardPreAuthorizationRow>

    /**
     * As cauções ainda capturáveis pela situação guardada (`ACTIVE`, `PARTIALLY_CAPTURED`; as vencidas também, que só
     * a leitura reconhece) com a validade em [from] (inclusive) a [to] (exclusive), em ordem de validade e id, depois
     * da posição.
     */
    fun expiring(
        from: Instant,
        to: Instant,
        after: Pair<Instant, UUID>?,
        limit: Int,
    ): List<CardPreAuthorizationRow>
}

/** Uma caução com a liberação (se houve) e os ids dos recebimentos das capturas, em ordem de registro. */
data class CardPreAuthorizationRow(
    val preAuthorization: CardPreAuthorization,
    val release: PreAuthorizationRelease?,
    val captureIds: List<PaymentId>,
)

/**
 * Os pedidos de caução por cartão integrada na conta (E04 do M7, `billing.card_authorization_request`), na transação
 * corrente: linhas imutáveis, nunca atualizadas nem apagadas.
 */
interface CardAuthorizationRequestStore {
    fun add(request: CardAuthorizationRequest)

    /** O pedido, sem trava; `null` se não existe. */
    fun find(id: CardAuthorizationRequestId): CardAuthorizationRequest?

    /** Os pedidos das pré-autorizações [authorizationIds] (`card_authorization_id`, único); os ausentes não vêm. */
    fun ofAuthorizations(authorizationIds: Collection<UUID>): List<CardAuthorizationRequest>

    /** Todos os pedidos da conta, em ordem de registro (a conta tem poucos). */
    fun allOf(folioId: FolioId): List<CardAuthorizationRequest>

    /** Os pedidos da conta em ordem de registro (id UUIDv7), depois de [afterId]. */
    fun page(
        folioId: FolioId,
        afterId: UUID?,
        limit: Int,
    ): List<CardAuthorizationRequest>
}

/**
 * Os pedidos de recebimento na conta (E15 do M7, `billing.receipt_request`), na transação corrente: linhas de fluxo
 * mutáveis (a situação), nunca apagadas.
 */
interface ReceiptRequestStore {
    fun add(request: ReceiptRequest)

    /** O pedido, sem trava; `null` se não existe. */
    fun find(id: ReceiptRequestId): ReceiptRequest?

    /** O pedido com a linha travada (`SELECT … FOR UPDATE`); `null` se não existe. */
    fun forUpdate(id: ReceiptRequestId): ReceiptRequest?

    /** O pedido da intenção de pagamento [intentId] com a linha travada; `null` se a intenção não tem pedido. */
    fun forUpdateByIntent(intentId: UUID): ReceiptRequest?

    /** O pedido da intenção de pagamento [intentId], sem trava; `null` se a intenção não tem pedido. */
    fun findByIntent(intentId: UUID): ReceiptRequest?

    /** Os pedidos da conta em ordem de registro (id UUIDv7), depois de [afterId], só da [status] se informada. */
    fun page(
        folioId: FolioId,
        status: ReceiptRequestStatus?,
        afterId: UUID?,
        limit: Int,
    ): List<ReceiptRequest>

    /**
     * Os pedidos de qualquer conta que ainda aguardam o pagamento (`AWAITING_PAYMENT`), em ordem de registro (id
     * UUIDv7), depois de [afterId], sem trava: a busca das intenções pagas sem pagamento na conta (M7 E34).
     */
    fun awaitingPayment(
        afterId: UUID?,
        limit: Int,
    ): List<ReceiptRequest>

    /** Grava a situação, a confirmação e o pagamento do pedido lido com [forUpdate] e avança a versão. */
    fun save(request: ReceiptRequest)
}

/**
 * Os pedidos de reembolso integrado na conta (E17 do M7, `billing.refund_request`), na transação corrente: linhas de
 * fluxo mutáveis (a situação), nunca apagadas.
 */
interface RefundRequestStore {
    fun add(request: RefundRequest)

    /** O pedido, sem trava; `null` se não existe. */
    fun find(id: RefundRequestId): RefundRequest?

    /** O pedido com a linha travada (`SELECT … FOR UPDATE`); `null` se não existe. */
    fun forUpdate(id: RefundRequestId): RefundRequest?

    /** O pedido da devolução [refundId] do `payments` com a linha travada; `null` se a devolução não tem pedido. */
    fun forUpdateByRefund(refundId: UUID): RefundRequest?

    /**
     * A soma dos pedidos em andamento (`AWAITING_REFUND` e `UNALLOCATED`) do recebimento [paymentId], sem o pedido
     * [excluding] (o que se confere a si mesmo).
     */
    fun pendingAmountOf(
        paymentId: PaymentId,
        excluding: RefundRequestId? = null,
    ): Money

    /**
     * A soma dos reembolsos manuais do recebimento [paymentId] registrados a partir de [since]: as linhas de reembolso
     * que nenhum pedido de reembolso integrado registrou (E32 do M7, o uso da prova da recusa).
     */
    fun manualRefundedSince(
        paymentId: PaymentId,
        since: Instant,
    ): Money

    /** Os pedidos da conta em ordem de registro (id UUIDv7), depois de [afterId], só da [status] se informada. */
    fun page(
        folioId: FolioId,
        status: RefundRequestState?,
        afterId: UUID?,
        limit: Int,
    ): List<RefundRequest>

    /** Grava a situação, a resolução, o código e o reembolso do pedido lido com [forUpdate] e avança a versão. */
    fun save(request: RefundRequest)
}
