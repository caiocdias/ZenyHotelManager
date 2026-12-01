package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.ExceptionClasses
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * O envio da cobrança Pix (E15 do M7, D2) ou da order do Smart POS (E22 do M7, D3) de um pedido de recebimento ao
 * provedor, **sem transação**: o `payments` recusa transação ativa e o provedor nunca é chamado dentro de uma
 * (ARCHITECTURE §12). Roda depois de [ReceiptRequestService.request] retornar, nunca num `afterCommit`. Nenhuma exceção
 * escapa: o envio que falha, ou a releitura que falha, vai ao log só com a classe ([ExceptionClasses.chain], sem a
 * mensagem, que pode trazer o copia-e-cola), e a resposta sai com o pedido relido (sem copia-e-cola, ou a order com o
 * envio pendente: o job do `payments` envia depois). Assim nenhum `500` fica guardado pela `Idempotency-Key` e nenhum
 * `409` libera a chave depois de a cobrança existir (ARCHITECTURE §7, caso de uso com mais de uma transação).
 */
@Service
class ReceiptRequestCharges(
    private val payments: PaymentsApi,
    private val requests: ReceiptRequestService,
) {
    /**
     * Envia a cobrança do pedido [id] e devolve o pedido relido. Se a releitura também falha, devolve o [fallback]
     * (o pedido como saiu de `request`); sem ele, a falha da releitura sobe.
     */
    @Suppress("TooGenericExceptionCaught") // o envio nunca pode virar 500 depois de a cobrança existir
    fun send(
        id: ReceiptRequestId,
        fallback: ReceiptRequestView? = null,
    ): ReceiptRequestView {
        try {
            val request = fallback ?: requests.reread(id)
            val intentId = PaymentIntentId(request.paymentIntentId)
            // O cartão TEF não tem nada a enviar: o resultado vem do reporte do terminal. O Smart POS (a intenção com
            // operação de terminal) envia a order ao terminal.
            when {
                request.method == PaymentMethod.PIX -> {
                    payments.sendPixCharge(intentId)
                }

                // Só a intenção com operação de terminal: a captura Smart POS (E04) é enviada pela caução.
                request.card?.mode == CardMode.SMART_POS && payments.terminalOperation(intentId) != null -> {
                    payments.sendTerminalOperation(intentId)
                }
            }
        } catch (e: Exception) {
            log.warn("Pedido de recebimento {}: envio da cobrança falhou ({})", id, ExceptionClasses.chain(e))
        }
        return try {
            requests.reread(id)
        } catch (e: Exception) {
            log.warn("Pedido de recebimento {}: releitura falhou ({})", id, ExceptionClasses.chain(e))
            fallback ?: throw e
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ReceiptRequestCharges::class.java)
    }
}
