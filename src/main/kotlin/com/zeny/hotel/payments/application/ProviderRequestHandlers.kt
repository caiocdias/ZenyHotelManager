package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.shared.Money
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration

/**
 * O envio e a consulta de uma operação de pedido ao provedor (D5 da E14 do M7). Roda **fora de transação do banco**.
 * Falha do provedor sobe como [PaymentProviderException]; falha nossa antes da chamada (dado que falta, capacidade
 * ausente), como [LocalRequestFailure], sem chamar nada.
 */
interface ProviderRequestHandler {
    val operation: ProviderRequestOperation

    /** Cria o recurso no provedor com a referência idempotente do pedido. */
    fun send(request: PaymentProviderRequest): ProviderWriteResult

    /**
     * Procura o recurso do pedido no provedor: [Reconciliation.NotFound] só quando o adaptador lança `NOT_FOUND` para o
     * recurso consultado; o que não casa ou falha (salvo `NOT_CONFIGURED`, que sobe) é [Reconciliation.Ambiguous].
     */
    fun reconcile(request: PaymentProviderRequest): Reconciliation
}

/** O que a consulta do recurso de um pedido provou. */
sealed interface Reconciliation {
    /** O recurso existe e casa com o pedido. */
    data class Found(
        val result: ProviderWriteResult,
    ) : Reconciliation

    /** O provedor provou que o recurso não existe: o reenvio com a mesma referência é seguro. */
    data object NotFound : Reconciliation

    /** Nada foi provado: a marca fica, e nada é reenviado. */
    data object Ambiguous : Reconciliation
}

/**
 * Falha nossa antes de qualquer chamada ao provedor, com o [code] local estável ([REQUEST_INVALID] ou
 * [CAPABILITY_MISSING]). A mensagem só traz o código.
 */
class LocalRequestFailure(
    val code: String,
) : RuntimeException("Pedido ao provedor recusado localmente: $code") {
    companion object {
        /**
         * O pedido não pode sair: intenção que não está pendente, sem validade ou vencida, sem `endToEndId`, devolução
         * que não está pedida, ou recurso inexistente.
         */
        const val REQUEST_INVALID = "REQUEST_INVALID"

        /** O provedor do pedido não tem a capacidade da operação. */
        const val CAPABILITY_MISSING = "CAPABILITY_MISSING"

        /**
         * O adquirente recusou a captura (`409`) e a order não mostra a nossa captura: nada foi capturado e não há o
         * que repetir (E26 do M7). Falha definitiva do pedido.
         */
        const val TERMINAL_ORDER_NOT_CAPTURABLE = "TERMINAL_ORDER_NOT_CAPTURABLE"
    }
}

/**
 * A intenção dona do pedido: as operações dos handlers de intenção sempre a têm (o banco exige); sem ela o pedido não
 * pode sair ([LocalRequestFailure.REQUEST_INVALID]).
 */
internal fun PaymentProviderRequest.requireIntent(): PaymentIntentId =
    paymentIntentId ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

/** Os handlers registrados, por operação; operação repetida impede o boot. A operação sem handler não é enviada. */
@Component
class ProviderRequestHandlers(
    handlers: List<ProviderRequestHandler>,
) {
    private val byOperation: Map<ProviderRequestOperation, ProviderRequestHandler> =
        handlers.groupBy { it.operation }.mapValues { (operation, found) ->
            check(found.size == 1) { "Handler de $operation registrado ${found.size} vezes" }
            found.single()
        }

    operator fun get(operation: ProviderRequestOperation): ProviderRequestHandler? = byOperation[operation]
}

/**
 * A criação da cobrança Pix da intenção (`CREATE_PIX_CHARGE`): pelo provedor da intenção ([PaymentProviders.pixCharges],
 * nunca a seleção, RF-PAG-06), com o `txid` do pedido, o valor da intenção e a validade que ainda resta dela. Só sai
 * com a intenção ainda `PENDING` (D3 da E02 do M7: uma intenção vencida, recusada ou paga não ganha cobrança viva). A
 * consulta acha a cobrança pelo `txid` e só a aceita se o `txid` e o valor casam. A criação e a consulta devolvem o
 * copia-e-cola da cobrança, quando o provedor o dá e ele está no formato ([ProviderIds.isCopyAndPaste]): fora dele, a
 * resposta da criação é ambígua (`UNKNOWN_OUTCOME`, a conciliação decide) e a cobrança achada pela consulta é gravada
 * `SENT` sem o copia-e-cola (ela existe e casa; só não há QR a mostrar).
 */
@Component
class PixChargeRequestHandler(
    private val intents: PaymentIntentStore,
    private val providers: PaymentProviders,
    private val clock: Clock,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.CREATE_PIX_CHARGE

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val intent = intentOf(request)
        val expiresAt =
            intent.expiresAt?.takeIf { intent.status == PaymentIntentStatus.PENDING }
                ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        val expiresIn = Duration.between(clock.instant(), expiresAt)
        if (expiresIn.seconds <= 0) throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        val created =
            capability(request).createCharge(
                NewPixCharge(request.idempotencyReference, intent.amount, expiresIn, request.id.toString()),
            )
        return ProviderWriteResult(created.txid, requireCopyAndPasteFormat(created.copyAndPaste))
    }

    /** O copia-e-cola da criação, se no formato; fora dele, a resposta é ambígua (`UNKNOWN_OUTCOME`). */
    private fun requireCopyAndPasteFormat(copyAndPaste: String?): String? {
        if (copyAndPaste != null && !ProviderIds.isCopyAndPaste(copyAndPaste)) {
            throw PaymentProviderException(ProviderFailure.UNKNOWN_OUTCOME, null, CREATE_CHARGE)
        }
        return copyAndPaste
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation {
        val intent = intentOf(request)
        val pix = capability(request)
        return reconciling(request) {
            val found = pix.charge(request.idempotencyReference, request.id.toString())
            if (found.txid == request.idempotencyReference && found.amount == intent.amount) {
                Reconciliation.Found(
                    ProviderWriteResult(found.txid, found.copyAndPaste?.takeIf(ProviderIds::isCopyAndPaste)),
                )
            } else {
                Reconciliation.Ambiguous
            }
        }
    }

    private fun intentOf(request: PaymentProviderRequest) =
        intents.intent(request.requireIntent()) ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    private fun capability(request: PaymentProviderRequest): PixChargeProvider =
        providers.pixCharges(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)

    private companion object {
        /** A operação na falha ambígua do copia-e-cola fora do formato. */
        const val CREATE_CHARGE = "createCharge"
    }
}

/**
 * A devolução de uma intenção confirmada (`REFUND`), pelo provedor da intenção, com a referência do pedido (a da
 * devolução) e o valor da devolução. Só sai com a devolução ainda `REQUESTED` (D3 da E02 do M7).
 *
 * - Pix recebido ([PaymentProviders.refunds]): pelo `endToEndId` da intenção. A consulta acha a devolução pelo par e
 *   só a aceita se o id e o valor casam; o id remoto é o `rtrId`.
 * - Venda Smart POS (E24 do M7, [PaymentProviders.terminals]): o reembolso total da order da intenção
 *   ([TerminalProvider.refundOperation]). O id remoto é o id do reembolso no adquirente ou, na recusa sem id (`409`), a
 *   referência da devolução, que a verificação lê como não feita sem consultar. A conciliação consulta a order: um só
 *   reembolso, do valor da devolução, é o dela (`Found`; custo aceito: um reembolso feito fora do servidor seria tomado
 *   como o nosso); a order aprovada sem reembolso prova que ele não existe (`NotFound`, reenvio com a mesma chave); o
 *   resto, inclusive a order que não se acha, é `Ambiguous`.
 */
@Component
class RefundRequestHandler(
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val providers: PaymentProviders,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.REFUND

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val target = targetOf(request)
        if (target.status != PaymentRefundStatus.REQUESTED) {
            throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        }
        return when (target) {
            is Target.Pix -> sendPix(request, target)
            is Target.Card -> sendCard(request, target)
        }
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation =
        when (val target = targetOf(request)) {
            is Target.Pix -> reconcilePix(request, target)
            is Target.Card -> reconcileCard(request, target)
        }

    private fun sendPix(
        request: PaymentProviderRequest,
        target: Target.Pix,
    ): ProviderWriteResult {
        val created =
            pixCapability(request).refund(
                NewProviderRefund(
                    target.endToEndId,
                    request.idempotencyReference,
                    target.amount,
                    request.id.toString(),
                ),
            )
        return ProviderWriteResult(created.returnId)
    }

    private fun reconcilePix(
        request: PaymentProviderRequest,
        target: Target.Pix,
    ): Reconciliation {
        val provider = pixCapability(request)
        return reconciling(request) {
            val found = provider.refundStatus(target.endToEndId, request.idempotencyReference, request.id.toString())
            if (found.refundId == request.idempotencyReference && found.amount == target.amount) {
                Reconciliation.Found(ProviderWriteResult(found.returnId))
            } else {
                Reconciliation.Ambiguous
            }
        }
    }

    private fun sendCard(
        request: PaymentProviderRequest,
        target: Target.Card,
    ): ProviderWriteResult {
        val refunded =
            cardCapability(request).refundOperation(
                NewTerminalRefund(target.orderId, request.idempotencyReference, target.amount, request.id.toString()),
            )
        // A recusa sem id grava a nossa referência: o marcador que a verificação lê como não feita.
        return ProviderWriteResult(refunded.providerRefundId ?: request.idempotencyReference)
    }

    private fun reconcileCard(
        request: PaymentProviderRequest,
        target: Target.Card,
    ): Reconciliation {
        val terminal = cardCapability(request)
        return reconciling(request) {
            val order =
                try {
                    terminal.operation(target.orderId, request.id.toString())
                } catch (e: PaymentProviderException) {
                    // A order que não se acha não prova nada do reembolso: nunca reenvia por ela.
                    if (e.failure == ProviderFailure.NOT_FOUND) return@reconciling Reconciliation.Ambiguous
                    throw e
                }
            val refund = order.refund
            val refundId = refund?.providerRefundId
            when {
                order.orderId != target.orderId -> {
                    Reconciliation.Ambiguous
                }

                refund == null && order.state == TerminalOperationState.APPROVED -> {
                    Reconciliation.NotFound
                }

                refundId != null && refund.amount == target.amount -> {
                    Reconciliation.Found(
                        ProviderWriteResult(refundId),
                    )
                }

                else -> {
                    Reconciliation.Ambiguous
                }
            }
        }
    }

    /** O que se envia: a devolução (valor e situação local) e o caminho até o provedor. */
    private sealed interface Target {
        val amount: Money
        val status: PaymentRefundStatus

        /** Um Pix recebido, pelo `endToEndId` da intenção. */
        data class Pix(
            val endToEndId: String,
            override val amount: Money,
            override val status: PaymentRefundStatus,
        ) : Target

        /** Uma venda Smart POS, pela order enviada da intenção. */
        data class Card(
            val orderId: String,
            override val amount: Money,
            override val status: PaymentRefundStatus,
        ) : Target
    }

    private fun targetOf(request: PaymentProviderRequest): Target {
        val refund =
            request.refundId?.let(refunds::refund) ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        val endToEndId = intents.intent(request.requireIntent())?.endToEndId
        if (endToEndId != null) return Target.Pix(endToEndId, refund.amount, refund.status)
        val orderId =
            intents.terminalOrder(request.requireIntent())?.orderId
                ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)
        return Target.Card(orderId, refund.amount, refund.status)
    }

    private fun pixCapability(request: PaymentProviderRequest): RefundProvider =
        providers.refunds(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)

    private fun cardCapability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)
}

/**
 * A consulta do [request] como prova: `NOT_FOUND` do adaptador é [Reconciliation.NotFound]; `NOT_CONFIGURED` sobe (nada
 * saiu); outra falha do provedor é [Reconciliation.Ambiguous], e ela vai só ao log (id, operação, provedor e falha).
 */
internal fun reconciling(
    request: PaymentProviderRequest,
    query: () -> Reconciliation,
): Reconciliation =
    try {
        query()
    } catch (e: PaymentProviderException) {
        when (e.failure) {
            ProviderFailure.NOT_FOUND -> {
                Reconciliation.NotFound
            }

            ProviderFailure.NOT_CONFIGURED -> {
                throw e
            }

            else -> {
                reconcileLog.info(
                    "Pagamentos: consulta do pedido {} ({}, {}) sem prova: {}",
                    request.id,
                    request.operation,
                    request.provider.value,
                    e.failure,
                )
                Reconciliation.Ambiguous
            }
        }
    }

private val reconcileLog: Logger = LoggerFactory.getLogger(ProviderRequestHandler::class.java)
