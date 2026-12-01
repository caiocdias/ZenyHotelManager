package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.domain.CardAuthorization
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * A captura, no terminal, da order da pré-autorização Smart POS (`CAPTURE_TERMINAL_AUTHORIZATION`, D3 da E26 do M7):
 * pelo provedor do pedido ([PaymentProviders.terminals]), na order que o pedido `START_TERMINAL_AUTHORIZATION` da
 * pré-autorização da intenção já gravou (`SENT`), com o valor da intenção de captura e a referência do pedido como
 * chave idempotente. O id remoto do pedido é o id da order.
 *
 * **A captura só sai se ainda cabe**, como o início da E18: a intenção `PENDING` antes do `expiresAt`, a
 * pré-autorização `AUTHORIZED`, não segura e sem liberação pedida. Senão o envio não escreve: `REQUEST_INVALID` sem a
 * marca de escrita; `UNKNOWN_OUTCOME` com ela, que a mantém para a conciliação.
 *
 * `Captured` que é a nossa captura (aprovada, `MANUAL`, o pagamento da pré-autorização e o valor da intenção) é
 * enviado.
 * `NotCapturable` consulta a order: se ela mostra a nossa captura, é enviado, sem segunda escrita; senão nada foi
 * capturado e o pedido falha de vez, `TERMINAL_ORDER_NOT_CAPTURABLE` (com o alerta da E14).
 *
 * A conciliação consulta a order: a nossa captura é [Reconciliation.Found]; a order `AUTHORIZED` é
 * [Reconciliation.NotFound] (o reenvio com a mesma chave é seguro) **só se a captura ainda cabe**; qualquer outra
 * situação, outra captura ou a falha da consulta (inclusive a order que o provedor não conhece) é
 * [Reconciliation.Ambiguous]. Fora do que cabe, `NotFound` nunca sai: o reenvio cairia na recusa e apagaria a marca.
 */
@Component
@Suppress("LongParameterList") // as portas do que a captura confere
class TerminalCaptureRequestHandler(
    private val intents: PaymentIntentStore,
    private val authorizations: CardAuthorizationStore,
    private val terminals: TerminalAuthorizationStore,
    private val requests: PaymentProviderRequestStore,
    private val providers: PaymentProviders,
    private val clock: Clock,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.CAPTURE_TERMINAL_AUTHORIZATION

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val target = targetOf(request)
        if (!target.stillFits()) refuse(request)
        val provider = capability(request)
        val capture =
            TerminalOperationCapture(
                target.orderId,
                request.idempotencyReference,
                target.intent.amount,
                request.id.toString(),
            )
        return when (val result = provider.captureOperation(capture)) {
            is TerminalCaptureResult.Captured -> {
                // A resposta que não é a nossa captura não confirma nada: a conciliação decide.
                if (!target.isOurCapture(result.status)) uncertain()
                ProviderWriteResult(result.status.orderId)
            }

            TerminalCaptureResult.NotCapturable -> {
                val order = provider.operation(target.orderId, request.id.toString())
                if (!target.isOurCapture(order)) notCapturable()
                ProviderWriteResult(order.orderId)
            }
        }
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation {
        val target = targetOf(request)
        val provider = capability(request)
        val result =
            reconciling(request) {
                val order =
                    try {
                        provider.operation(target.orderId, request.id.toString())
                    } catch (e: PaymentProviderException) {
                        // A order que o provedor não conhece não prova que a captura não saiu.
                        if (e.failure == ProviderFailure.NOT_FOUND) return@reconciling Reconciliation.Ambiguous
                        throw e
                    }
                when {
                    target.isOurCapture(order) -> Reconciliation.Found(ProviderWriteResult(order.orderId))
                    target.isStillAuthorized(order) -> Reconciliation.NotFound
                    else -> Reconciliation.Ambiguous
                }
            }
        // Só a captura que ainda cabe admite o reenvio: fora disso, quem decide é a verificação da pré-autorização.
        return if (result is Reconciliation.NotFound && !target.stillFits()) Reconciliation.Ambiguous else result
    }

    /**
     * A recusa do envio de uma captura que já não cabe. Sem a marca, nada saiu: `REQUEST_INVALID`, a falha local. Com a
     * marca, uma escrita anterior pode existir: `UNKNOWN_OUTCOME`, que a mantém (a falha local a apagaria).
     */
    private fun refuse(request: PaymentProviderRequest): Nothing = if (request.inFlight) uncertain() else invalid()

    private fun uncertain(): Nothing =
        throw PaymentProviderException(ProviderFailure.UNKNOWN_OUTCOME, null, SEND_OPERATION)

    private fun notCapturable(): Nothing = throw LocalRequestFailure(LocalRequestFailure.TERMINAL_ORDER_NOT_CAPTURABLE)

    private fun invalid(): Nothing = throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    /** A intenção de captura, a pré-autorização dela e a order que o pedido de início gravou. */
    private inner class Target(
        val intent: PaymentIntent,
        val authorization: CardAuthorization,
        val orderId: String,
        private val held: Boolean,
        private val releaseAsked: Boolean,
    ) {
        /** A captura ainda cabe: a intenção pendente na validade e a pré-autorização livre para capturar. */
        fun stillFits(): Boolean {
            val expiresAt = intent.expiresAt
            return intent.status == PaymentIntentStatus.PENDING &&
                expiresAt != null &&
                clock.instant() < expiresAt &&
                authorization.status == CardAuthorizationStatus.AUTHORIZED &&
                !held &&
                !releaseAsked
        }

        /** A order segue esperando a captura: o reenvio com a mesma chave é seguro. */
        fun isStillAuthorized(order: TerminalOperationStatus): Boolean =
            order.orderId == orderId && order.state == TerminalOperationState.AUTHORIZED

        /** A order mostra a nossa captura: aprovada, manual, o pagamento da pré-autorização e o valor da intenção. */
        fun isOurCapture(order: TerminalOperationStatus): Boolean =
            order.orderId == orderId &&
                order.state == TerminalOperationState.APPROVED &&
                order.capture == TerminalCaptureMode.MANUAL &&
                order.amount == authorization.amount &&
                order.payment?.paymentId == authorization.providerPaymentId &&
                order.payment?.amount == intent.amount
    }

    private fun targetOf(request: PaymentProviderRequest): Target {
        val intent =
            intents.intent(request.requireIntent()) ?: invalid()
        val authorizationId = intent.cardAuthorizationId ?: invalid()
        val authorization =
            authorizations.find(authorizationId) ?: invalid()
        val orderId =
            requests
                .findByAuthorization(authorizationId, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION)
                ?.takeIf { it.status == ProviderRequestStatus.SENT }
                ?.remoteRef
                ?: invalid()
        val terminal = terminals.find(authorizationId) ?: invalid()
        val releaseAsked =
            requests.findByAuthorization(authorizationId, ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION) !=
                null
        return Target(intent, authorization, orderId, terminal.heldReason != null, releaseAsked)
    }

    private fun capability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)

    private companion object {
        /** A operação da porta, no texto fixo da falha. */
        const val SEND_OPERATION = "captureOperation"
    }
}
