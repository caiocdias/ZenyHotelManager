package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.domain.PaymentProviderSettings

/** Ações e entidades da trilha do `payments`. */
object PaymentsAudit {
    const val PAYMENT_INTENT = "payments.payment-intent"
    const val START_INTENT = "payments.payment-intent.start"

    /** A configuração de um provedor integrado; o id da entidade na trilha é o código do provedor. */
    const val PROVIDER_SETTINGS = "payments.provider-settings"
    const val UPDATE_PROVIDER_SETTINGS = "payments.provider-settings.update"
    const val CLEAR_PROVIDER_CREDENTIALS = "payments.provider-settings.clear-credentials"
}

/**
 * O retrato da configuração de um provedor para a trilha (D7 da E01 do M7): sem `clientId` nem segredo, só se existem.
 * A [version] sobe a cada mudança gravada, inclusive a troca só do segredo ou só do `clientId`, que de outro modo não
 * apareceriam.
 */
internal data class PaymentProviderSettingsAuditState(
    val environment: String,
    val clientIdSet: Boolean,
    val secretSet: Boolean,
    val enabled: Boolean,
    val version: Long?,
)

internal fun PaymentProviderSettings.auditState() =
    PaymentProviderSettingsAuditState(
        environment = environment.name,
        clientIdSet = clientId != null,
        secretSet = clientSecret != null,
        enabled = enabled,
        version = version,
    )
