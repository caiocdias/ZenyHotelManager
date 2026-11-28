package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import java.time.Instant

/**
 * Uma chamada HTTP a um provedor de pagamento, como entra no registro de integração (D10 da E01 do M7): sem texto
 * livre. [outcome] é `SUCCESS` ou o nome de um [ProviderFailure]; [correlationRef] é o id do pedido ou da intenção, e
 * [remoteRef] o identificador da operação no provedor (`txid`, `endToEndId`, id de devolução do servidor, `rtrId` ou id
 * da order do terminal): fora desses formatos, vai `null`.
 */
data class PaymentIntegrationCall(
    val provider: PaymentProviderCode,
    val operation: String,
    val environment: PaymentProviderEnvironment,
    val outcome: String,
    val httpStatus: Int?,
    val durationMs: Long,
    val correlationRef: String?,
    val remoteRef: String?,
)

/** A última falha registrada de um provedor num ambiente: quando e qual o resultado. */
data class PaymentProviderLastFailure(
    val at: Instant,
    val outcome: String,
)

/**
 * O registro de integração dos provedores (`payments.integration_call`, *append-only*). O adaptador chama [record] uma
 * vez por chamada HTTP; o registro é gravado em transação própria (fica mesmo se o chamador desfizer a dele) e nunca
 * lança. As leituras servem ao status e às métricas.
 */
interface PaymentIntegrationLog {
    fun record(call: PaymentIntegrationCall)

    fun lastSuccessAt(
        code: PaymentProviderCode,
        environment: PaymentProviderEnvironment,
    ): Instant?

    fun lastFailure(
        code: PaymentProviderCode,
        environment: PaymentProviderEnvironment,
    ): PaymentProviderLastFailure?
}
