package com.zeny.hotel.payments.application

/**
 * A conversão única da resposta do provedor em [ProviderObservation] (D2 da E01 do M7), usada pelo webhook e pela
 * consulta (E02) antes de [PaymentConfirmations.confirm]. Os tipos da porta já garantem a coerência (uma cobrança paga
 * traz exatamente um pagamento, com o `endToEndId` no padrão estrito do BCB e valor positivo); o adaptador trata a
 * resposta que não os cumpre como `UNKNOWN_OUTCOME`, e nada é confirmado.
 */
object ProviderObservations {
    /** Código estável da cobrança removida a pedido do recebedor. */
    const val CHARGE_REMOVED_BY_RECEIVER = "CHARGE_REMOVED_BY_RECEIVER"

    /** Código estável da cobrança removida pelo PSP. */
    const val CHARGE_REMOVED_BY_PROVIDER = "CHARGE_REMOVED_BY_PROVIDER"

    fun fromCharge(charge: PixChargeStatus): ProviderObservation =
        when (charge.state) {
            PixChargeState.ACTIVE -> {
                ProviderObservation.StillPending
            }

            PixChargeState.COMPLETED -> {
                val payment = checkNotNull(charge.payment) { "Cobrança paga sem pagamento" }
                ProviderObservation.Paid(payment.amount, payment.paidAt, payment.endToEndId)
            }

            PixChargeState.REMOVED_BY_RECEIVER -> {
                ProviderObservation.Failed(CHARGE_REMOVED_BY_RECEIVER)
            }

            PixChargeState.REMOVED_BY_PROVIDER -> {
                ProviderObservation.Failed(CHARGE_REMOVED_BY_PROVIDER)
            }
        }
}
