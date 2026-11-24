package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.application.PixWebhooks
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import com.zeny.hotel.shared.ServiceCredentialRealm
import com.zeny.hotel.shared.ServicePrincipal
import org.springframework.stereotype.Component

/**
 * O realm do webhook dos provedores de pagamento (D5 da E02 do M7; ARCHITECTURE §8.1): o segredo `zpw_…` gerado pelo
 * servidor vale só em `/api/v1/payments/webhooks/`. Recusa sem consulta o que não tem o prefixo, procura a credencial
 * pelo SHA-256 do segredo (índice único) e devolve o principal com o `webhook_credential_id` como id e a geração do
 * segredo como carimbo. O principal não diz o provedor: a `application` resolve o id e o compara com o caminho
 * ([com.zeny.hotel.payments.application.PixWebhooks]). Só lê: nada gravado, sem trilha. O segredo nunca vai a log nem
 * a mensagem de exceção.
 */
@Component
class PixWebhookRealm(
    private val settings: PaymentProviderSettingsStore,
) : ServiceCredentialRealm {
    override val name = PixWebhooks.REALM
    override val pathPrefix = "/api/v1/payments/webhooks/"
    override val openApiScheme = "paymentsWebhookToken"

    override fun authenticate(token: String): ServicePrincipal? =
        if (token.startsWith(PaymentProviderSettings.WEBHOOK_SECRET_PREFIX)) {
            settings.webhookCredential(PaymentProviderSettings.webhookSecretHashOf(token))?.let {
                ServicePrincipal(name, it.credentialId, it.generation.toString())
            }
        } else {
            null
        }
}
