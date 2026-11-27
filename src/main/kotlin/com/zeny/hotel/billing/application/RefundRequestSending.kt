package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.ExceptionClasses
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * O envio da devolução de um pedido de reembolso ao provedor (E17 do M7, D3), **sem transação**: o `payments` recusa
 * transação ativa e o provedor nunca é chamado dentro de uma (ARCHITECTURE §12). Roda depois de
 * [RefundRequestService.request] retornar, nunca num `afterCommit`.
 *
 * Nenhuma exceção escapa: o envio que falha, ou a releitura que falha, vai ao log só com a classe
 * ([ExceptionClasses.chain], sem a mensagem), e a resposta sai com o pedido relido (envio pendente: o job do `payments`
 * envia depois). Assim nenhum `500` fica guardado pela `Idempotency-Key` e nenhum `409` libera a chave depois de a
 * devolução existir (ARCHITECTURE §7, caso de uso com mais de uma transação).
 */
@Service
class RefundRequestSending(
    private val payments: PaymentsApi,
    private val requests: RefundRequestService,
) {
    /**
     * Envia a devolução do pedido [id] e devolve o pedido relido. Se a releitura também falha, devolve o [fallback]
     * (o pedido como saiu de `request`); sem ele, a falha da releitura sobe.
     */
    @Suppress("TooGenericExceptionCaught") // o envio nunca pode virar 500 depois de a devolução existir
    fun send(
        id: RefundRequestId,
        fallback: RefundRequestView? = null,
    ): RefundRequestView {
        try {
            payments.sendRefund((fallback ?: requests.reread(id)).refundId)
        } catch (e: Exception) {
            log.warn("Pedido de reembolso {}: envio da devolução falhou ({})", id, ExceptionClasses.chain(e))
        }
        return try {
            requests.reread(id)
        } catch (e: Exception) {
            log.warn("Pedido de reembolso {}: releitura falhou ({})", id, ExceptionClasses.chain(e))
            fallback ?: throw e
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(RefundRequestSending::class.java)
    }
}
