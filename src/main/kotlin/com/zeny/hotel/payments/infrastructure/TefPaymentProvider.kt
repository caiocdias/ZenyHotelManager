package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.PaymentProvider
import com.zeny.hotel.payments.application.ProviderOutcome
import com.zeny.hotel.payments.domain.PaymentIntent
import org.springframework.stereotype.Component

/**
 * O provedor `TEF` (D3 da E03 do M7, H14): o cartão passado no terminal do hotel, **não integrado** (como o `MANUAL`:
 * sem linha de configuração, sem credencial e sem pedido ao provedor). Só deixa a intenção `PENDING`, sem referência
 * (o NSU fica só na transação de cartão, por causa do índice único da referência da intenção); quem confirma é o
 * reporte do cliente TEF ([com.zeny.hotel.payments.PaymentsApi.reportCardResult]).
 */
@Component
class TefPaymentProvider : PaymentProvider {
    override val code = PaymentProviderCode.TEF

    override fun start(
        intent: PaymentIntent,
        reference: String?,
    ): ProviderOutcome = ProviderOutcome.Pending(null)
}
