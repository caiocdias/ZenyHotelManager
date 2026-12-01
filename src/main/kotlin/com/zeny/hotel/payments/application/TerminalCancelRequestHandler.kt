package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.stereotype.Component

/**
 * O cancelamento, no terminal, da order da intenção Smart POS vencida (`CANCEL_TERMINAL_OPERATION`, E24 do M7): pelo
 * provedor da intenção ([PaymentProviders.terminals]), na order que o pedido de início já gravou (o id remoto do
 * `START_TERMINAL_OPERATION`, que precisa estar `SENT`), com a referência do pedido de cancelamento como chave
 * idempotente. Order já final (`409`) também termina `SENT`: o aprovado achado depois pela verificação é a divergência
 * da E18. O id remoto do pedido é o id da order.
 *
 * A conciliação consulta a order: final (cancelada, aprovada ou recusada) não há mais o que cancelar, e o pedido
 * termina [Reconciliation.Found]; ainda pendente é [Reconciliation.NotFound], porque cancelar é idempotente e o reenvio
 * com a mesma chave é seguro; qualquer falha da consulta (inclusive order inexistente) é [Reconciliation.Ambiguous].
 */
@Component
class TerminalCancelRequestHandler(
    private val requests: PaymentProviderRequestStore,
    private val providers: PaymentProviders,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.CANCEL_TERMINAL_OPERATION

    override fun send(request: PaymentProviderRequest): ProviderWriteResult {
        val orderId = orderIdOf(request)
        capability(request).cancelOperation(
            TerminalOperationCancel(orderId, request.idempotencyReference, request.id.toString()),
        )
        return ProviderWriteResult(orderId)
    }

    override fun reconcile(request: PaymentProviderRequest): Reconciliation {
        val orderId = orderIdOf(request)
        val provider = capability(request)
        return reconciling(request) {
            try {
                if (provider.operation(orderId, request.id.toString()).final) {
                    Reconciliation.Found(ProviderWriteResult(orderId))
                } else {
                    Reconciliation.NotFound
                }
            } catch (e: PaymentProviderException) {
                // A order que o provedor não conhece não prova que o cancelamento não saiu.
                if (e.failure == ProviderFailure.NOT_FOUND) Reconciliation.Ambiguous else throw e
            }
        }
    }

    /** O id da order que o pedido de início gravou; sem ele (pedido não enviado), nada sai. */
    private fun orderIdOf(request: PaymentProviderRequest): String =
        requests
            .findByIntent(request.requireIntent(), ProviderRequestOperation.START_TERMINAL_OPERATION)
            ?.takeIf { it.status == ProviderRequestStatus.SENT }
            ?.remoteRef
            ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    private fun capability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)
}
