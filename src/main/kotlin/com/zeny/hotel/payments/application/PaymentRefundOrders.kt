package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.RefundRequestStatus
import com.zeny.hotel.payments.RefundStatus
import com.zeny.hotel.payments.RefundSupport
import com.zeny.hotel.payments.RefundView
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ErrorCode
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * A cadência da verificação de uma devolução pela consulta ao provedor (D4 da E16 do M7): quando verificar de novo e
 * quantas verificações já houve. Sem dado do provedor.
 */
data class RefundCheck(
    val refundId: UUID,
    val nextCheckAt: Instant,
    val checks: Int,
)

/**
 * Uma devolução pedida pela `PaymentsApi` como está gravada: a devolução (a intenção, o valor, a situação, o código da
 * recusa e os instantes do pedido e da confirmação ou recusa), a cadência da verificação e o pedido ao provedor
 * ([requestId], a situação dele e a marca de escrita em curso, [requestInFlight], com o ambiente dela,
 * [requestEnvironment]). Sem a referência enviada ao provedor.
 */
data class RefundRecord(
    val refundId: UUID,
    val intentId: PaymentIntentId,
    val amount: Money,
    val status: PaymentRefundStatus,
    val failureCode: String?,
    val requestedAt: Instant,
    val settledAt: Instant?,
    val nextCheckAt: Instant,
    val checks: Int,
    val requestId: UUID,
    val requestStatus: ProviderRequestStatus,
    val requestInFlight: Boolean,
    val requestEnvironment: PaymentProviderEnvironment?,
    val requestRemoteRef: String? = null,
)

/** A cadência das devoluções (`payments.refund_check`) e a leitura da devolução com ela, na transação corrente. */
interface RefundCheckStore {
    /** Grava a cadência de uma devolução; uma por devolução (a segunda lança). */
    fun add(check: RefundCheck)

    /**
     * A devolução [refundId] com a cadência e o pedido ao provedor; `null` se ela não existe ou não foi pedida pela
     * `PaymentsApi` (sem cadência ou sem pedido).
     */
    fun find(refundId: UUID): RefundRecord? = findAll(listOf(refundId))[refundId]

    /** As devoluções de [refundIds] como em [find], numa consulta só (E33 do M7). */
    fun findAll(refundIds: Collection<UUID>): Map<UUID, RefundRecord>

    /**
     * Até [limit] devoluções pedidas com a verificação devida em [now], as mais atrasadas primeiro (D4 e D5 da E16 do
     * M7); a devolução em estado final fica fora.
     */
    fun due(
        now: Instant,
        limit: Int,
    ): List<UUID>

    /**
     * Faz a cadência da devolução [refundId] andar: `checks + 1` e a próxima verificação em [nextCheckAt]; `false` se
     * ela não tem linha de cadência.
     */
    fun record(
        refundId: UUID,
        nextCheckAt: Instant,
    ): Boolean
}

/**
 * A devolução de um Pix recebido (D1 da E16 do M7) e o estorno da venda Smart POS (só total, E24 do M7), atrás da
 * [com.zeny.hotel.payments.PaymentsApi]: [request] cria a devolução, a cadência da verificação e o pedido ao provedor
 * da intenção na transação de quem chama; [send] envia o
 * pedido fora de transação, pelo [PaymentRequestSender], e relê a devolução. A devolução vai sempre pelo provedor da
 * intenção (RF-PAG-06), nunca pela seleção vigente. Não confere permissão (como o resto da `PaymentsApi`).
 */
@Service
@Suppress("LongParameterList") // as portas da devolução
class PaymentRefundOrders(
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefunds,
    private val checks: RefundCheckStore,
    private val requests: PaymentRequests,
    private val sender: PaymentRequestSender,
    private val providers: PaymentProviders,
    private val connections: PaymentProviderConnectionSource,
    private val properties: PaymentsProperties,
    private val tefRefunds: TefRefundStore,
    private val audit: AuditContext,
) {
    /**
     * Pede a devolução de [amount] da intenção [intentId]: confere, antes de gravar, que ela é um Pix recebido que o
     * provedor dela pode devolver agora (as recusas e a ordem estão na `PaymentsApi.requestRefund`); grava a devolução
     * ([PaymentRefunds.request], que trava a intenção e confere o disponível), a cadência (primeira verificação 30 s
     * depois do pedido) e o pedido ao provedor. `SUCCEEDED` é final, então a leitura sem trava da intenção é estável.
     */
    @Audited(PaymentsAudit.ORDER_REFUND)
    @Transactional
    fun request(
        intentId: PaymentIntentId,
        amount: Money,
    ): RefundView {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        requireRefundable(intent, amount)
        val refund = refunds.request(intent.id, amount)
        audit.created(PaymentsAudit.REFUND, refund.id) { refund.auditState() }
        checks.add(RefundCheck(refund.id, refund.requestedAt + FIRST_CHECK_DELAY, 0))
        val enqueued = requests.enqueueRefund(refund.id)
        return RefundView(
            refundId = refund.id,
            intentId = refund.intentId,
            amount = refund.amount,
            status = RefundStatus.valueOf(refund.status.name),
            requestStatus = RefundRequestStatus.valueOf(enqueued.status.name),
            failureCode = refund.failureCode,
            requestedAt = refund.requestedAt,
            settledAt = null,
        )
    }

    /** Envia o pedido da devolução [refundId], fora de transação, e devolve a devolução relida. */
    fun send(refundId: UUID): RefundView {
        // O provedor nunca é chamado dentro de uma transação do banco (ARCHITECTURE §12).
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "O envio da devolução não pode rodar dentro de uma transação."
        }
        val record = requireNotNull(checks.find(refundId)) { "Devolução $refundId sem pedido ao provedor" }
        sender.send(record.requestId)
        return checkNotNull(checks.find(refundId)) { "Devolução $refundId não relida" }.view()
    }

    /** A devolução [refundId]; `null` se ela não existe ou não foi pedida pela `PaymentsApi`. */
    @Transactional(readOnly = true)
    fun refund(refundId: UUID): RefundView? = checks.find(refundId)?.view()

    /** As devoluções de [refundIds] como em [refund], numa consulta (E33 do M7). */
    @Transactional(readOnly = true)
    fun refunds(refundIds: Collection<UUID>): Map<UUID, RefundView> =
        checks.findAll(refundIds).mapValues { it.value.view() }

    /**
     * Se o provedor da intenção [intentId] devolve o recebimento (D5 da E03 do M7), sem gravar nada: as mesmas provas
     * do pedido, na mesma ordem, mas a resposta é o motivo e não a recusa. Só o Pix confirmado com `endToEndId` e a
     * venda Smart POS confirmada, não segura e com a order enviada (E24 do M7) são devolvidos pelo provedor; falta
     * conexão dele, `PROVIDER_NOT_CONFIGURED`. O cartão TEF confirmado é estornado no terminal (E25 do M7,
     * [tefSupport]); a captura da pré-autorização Smart POS (E26 do M7) e o `MANUAL` não são devolvidos.
     */
    @Transactional(readOnly = true)
    fun support(intentId: PaymentIntentId): RefundSupport {
        val intent = requireNotNull(intents.intent(intentId)) { "Intenção de pagamento $intentId inexistente" }
        val terminalOrder = intents.terminalOrder(intentId)
        return when {
            intent.provider == PaymentProviderCode.TEF -> tefSupport(intent)

            // A captura da pré-autorização Smart POS (E26 do M7) não tem estorno pela order: o `billing` aceita o
            // reembolso manual (H14 c) até haver o estorno da captura (D8 da E26).
            intent.cardAuthorizationId != null -> RefundSupport.NOT_SUPPORTED

            terminalOrder != null -> cardSupport(intent, terminalOrder)

            providers.refunds(intent.provider) == null -> RefundSupport.NOT_SUPPORTED

            intent.status != PaymentIntentStatus.SUCCEEDED || intent.endToEndId == null -> RefundSupport.NOT_SUPPORTED

            connections.current(intent.provider) == null -> RefundSupport.PROVIDER_NOT_CONFIGURED

            else -> RefundSupport.SUPPORTED
        }
    }

    /**
     * O [RefundSupport] do cartão TEF (E25 do M7): a venda ou a captura confirmada é estornada no terminal e reportada
     * pelo cliente, com o TEF ligado; desligado, `PROVIDER_NOT_CONFIGURED` (como o pedido); não confirmado,
     * `NOT_SUPPORTED`.
     */
    private fun tefSupport(intent: PaymentIntent): RefundSupport =
        when {
            intent.status != PaymentIntentStatus.SUCCEEDED -> RefundSupport.NOT_SUPPORTED
            tefRefunds.approvedAfterFailure(intent.id.value) -> RefundSupport.NOT_SUPPORTED
            !properties.tef.enabled -> RefundSupport.PROVIDER_NOT_CONFIGURED
            else -> RefundSupport.SUPPORTED
        }

    /** O [RefundSupport] da venda Smart POS: as provas de [requireCardRefundable] sem o valor, como motivo. */
    private fun cardSupport(
        intent: PaymentIntent,
        order: IntentTerminalOrder,
    ): RefundSupport =
        when {
            providers.terminals(intent.provider) == null -> {
                RefundSupport.NOT_SUPPORTED
            }

            intent.status != PaymentIntentStatus.SUCCEEDED || order.held || order.returnedOutside ||
                order.orderId == null -> {
                RefundSupport.NOT_SUPPORTED
            }

            connections.current(intent.provider) == null -> {
                RefundSupport.PROVIDER_NOT_CONFIGURED
            }

            else -> {
                RefundSupport.SUPPORTED
            }
        }

    /** As recusas antes de gravar, na ordem da D1; a do disponível fica com o [PaymentRefunds.request]. */
    private fun requireRefundable(
        intent: PaymentIntent,
        amount: Money,
    ) {
        val terminalOrder = intents.terminalOrder(intent.id)
        if (terminalOrder != null) return requireCardRefundable(intent, terminalOrder, amount)
        if (providers.refunds(intent.provider) == null) refuse(PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED)
        if (intent.status != PaymentIntentStatus.SUCCEEDED) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED)
        }
        if (intent.endToEndId == null) refuse(PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED)
        if (connections.current(intent.provider) == null) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED)
        }
    }

    /**
     * As recusas do estorno da venda Smart POS (E24 do M7), nesta ordem: provedor sem terminal; intenção não confirmada
     * (inclusive a segura pendente); confirmada e segura, ou sem order enviada; provedor sem conexão; estorno que não é
     * o total do confirmado, ou com devolução não recusada já pedida (a corrida de dois cai no disponível, sob a
     * trava).
     */
    private fun requireCardRefundable(
        intent: PaymentIntent,
        order: IntentTerminalOrder,
        amount: Money,
    ) {
        if (providers.terminals(intent.provider) == null) refuse(PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED)
        if (intent.status != PaymentIntentStatus.SUCCEEDED) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED)
        }
        // A venda devolvida fora do servidor (E40 do M7): a order já foi reembolsada no terminal.
        if (order.held || order.returnedOutside || order.orderId == null) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED)
        }
        if (connections.current(intent.provider) == null) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED)
        }
        if (amount != intent.amount || refunds.committedAmount(intent.id) != Money.ZERO) {
            refuse(PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED)
        }
    }

    private fun refuse(code: ErrorCode): Nothing = throw BusinessRuleException(code, MESSAGES.getValue(code))

    private fun RefundRecord.view() =
        RefundView(
            refundId = refundId,
            intentId = intentId,
            amount = amount,
            status = RefundStatus.valueOf(status.name),
            requestStatus = RefundRequestStatus.valueOf(requestStatus.name),
            failureCode = failureCode,
            requestedAt = requestedAt,
            settledAt = settledAt,
        )

    private companion object {
        /** A primeira verificação da devolução pela consulta (D4). */
        val FIRST_CHECK_DELAY: Duration = Duration.ofSeconds(30)

        val MESSAGES: Map<ErrorCode, String> =
            mapOf(
                PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED to
                    "O pagamento não é um Pix recebido que o provedor dele devolve.",
                PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED to
                    "Só um pagamento confirmado pode ser devolvido.",
                PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED to
                    "O provedor do pagamento não está configurado e ligado para devolver.",
                PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED to
                    "O estorno de cartão é só do valor total do pagamento, uma vez.",
            )
    }
}
