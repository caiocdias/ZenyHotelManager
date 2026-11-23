package com.zeny.hotel.payments

/**
 * O ambiente do provedor de pagamento a que o servidor se conecta (D6 da E01 do M7), escolhido na configuração de cada
 * provedor integrado. Cada um tem a sua URL em `zeny.payments.providers.<código>`, nunca na configuração gravada.
 */
enum class PaymentProviderEnvironment {
    /** Homologação (sandbox) do provedor. */
    HOMOLOGATION,

    /** Produção: dinheiro de verdade. Um adaptador pode recusá-la (o provedor falso, D9). */
    PRODUCTION,
}
