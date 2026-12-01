package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import org.springframework.stereotype.Component

/**
 * O cancelamento, no terminal, da order da pré-autorização Smart POS vencida (`CANCEL_TERMINAL_AUTHORIZATION`, D8 da
 * E23 do M7): pelo provedor do pedido ([PaymentProviders.terminals]), na order que o pedido de início já gravou (o id
 * remoto do `START_TERMINAL_AUTHORIZATION`, que precisa estar `SENT`), com a referência do pedido de cancelamento como
 * chave idempotente. Order já final (`409`) também termina `SENT`: a aprovação achada depois pela verificação é a
 * divergência da D9. O id remoto do pedido é o id da order.
 *
 * A conciliação consulta a order (diferente da E24, onde qualquer order final encerra o pedido): `CANCELED` é
 * [Reconciliation.Found] (o cancelamento saiu); `PENDING` ou `AUTHORIZED` é [Reconciliation.NotFound], porque cancelar
 * é idempotente e o reenvio com a mesma chave é seguro (a order autorizada ainda tem o que cancelar); qualquer outra
 * situação (aprovada, recusada, reembolsada) ou falha da consulta é [Reconciliation.Ambiguous].
 */
@Component
class TerminalAuthorizationCancelHandler(
    private val requests: PaymentProviderRequestStore,
    private val providers: PaymentProviders,
) : ProviderRequestHandler {
    override val operation = ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION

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
                when (provider.operation(orderId, request.id.toString()).state) {
                    TerminalOperationState.CANCELED -> {
                        Reconciliation.Found(ProviderWriteResult(orderId))
                    }

                    TerminalOperationState.PENDING, TerminalOperationState.AUTHORIZED -> {
                        Reconciliation.NotFound
                    }

                    else -> {
                        Reconciliation.Ambiguous
                    }
                }
            } catch (e: PaymentProviderException) {
                // A order que o provedor não conhece não prova que o cancelamento não saiu.
                if (e.failure == ProviderFailure.NOT_FOUND) Reconciliation.Ambiguous else throw e
            }
        }
    }

    /** O id da order que o pedido de início gravou; sem ele (pedido não enviado), nada sai. */
    private fun orderIdOf(request: PaymentProviderRequest): String =
        request.cardAuthorizationId
            ?.let { requests.findByAuthorization(it, ProviderRequestOperation.START_TERMINAL_AUTHORIZATION) }
            ?.takeIf { it.status == ProviderRequestStatus.SENT }
            ?.remoteRef
            ?: throw LocalRequestFailure(LocalRequestFailure.REQUEST_INVALID)

    private fun capability(request: PaymentProviderRequest): TerminalProvider =
        providers.terminals(request.provider) ?: throw LocalRequestFailure(LocalRequestFailure.CAPABILITY_MISSING)
}
