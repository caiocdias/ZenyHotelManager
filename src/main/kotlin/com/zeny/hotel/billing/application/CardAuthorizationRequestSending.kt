package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.ExceptionClasses
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * O envio ao provedor do pedido de caução integrada (E04 do M7), **sem transação**: o `payments` recusa transação ativa
 * e o provedor nunca é chamado dentro de uma (ARCHITECTURE §12). Roda depois de [CardAuthorizationRequestService.request]
 * retornar, nunca num `afterCommit`. Nenhuma exceção escapa: o envio que falha, ou a releitura que falha, vai ao log só
 * com a classe ([ExceptionClasses.chain]) e a resposta sai com o pedido relido (o envio pendente: o job do `payments`
 * repete depois). Assim nenhum `500` fica guardado pela `Idempotency-Key` e nenhum `409` a libera depois de a
 * pré-autorização existir. O TEF não tem nada a enviar: o resultado vem do reporte do terminal.
 */
@Service
class CardAuthorizationRequestSending(
    private val payments: PaymentsApi,
    private val requests: CardAuthorizationRequestService,
) {
    /**
     * Envia a order de pré-autorização do pedido [view] (só no Smart POS) e devolve o pedido relido; se a releitura
     * também falha, devolve o próprio [view].
     */
    @Suppress("TooGenericExceptionCaught") // o envio nunca pode virar 500 depois de a pré-autorização existir
    fun sendAuthorization(view: CardAuthorizationRequestView): CardAuthorizationRequestView {
        if (view.mode != CardMode.SMART_POS) return view
        try {
            payments.sendCardAuthorization(CardAuthorizationId(view.authorizationId))
        } catch (e: Exception) {
            log.warn("Pedido de caução {}: envio da order falhou ({})", view.id, ExceptionClasses.chain(e))
        }
        return try {
            requests.reread(view.id)
        } catch (e: Exception) {
            log.warn("Pedido de caução {}: releitura falhou ({})", view.id, ExceptionClasses.chain(e))
            view
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(CardAuthorizationRequestSending::class.java)
    }
}
