package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.PermissionDeniedException
import com.zeny.hotel.shared.ServicePrincipal

/**
 * A conferência comum dos webhooks dos provedores (Pix e terminal): o [principal] precisa ser do realm
 * [PixWebhooks.REALM] e a credencial do webhook do provedor [code] do caminho. Outro provedor, credencial que já não
 * existe ou outro realm: `403 ACCESS_DENIED`, sem revelar nada mais.
 */
internal fun PaymentProviderSettingsStore.requireWebhookOwner(
    principal: ServicePrincipal,
    code: PaymentProviderCode,
) {
    if (principal.realm != PixWebhooks.REALM || webhookProviderOf(principal.id) != code) {
        throw PermissionDeniedException(ErrorCodes.ACCESS_DENIED, "Esta credencial não vale para este provedor.")
    }
}
