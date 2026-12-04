package com.zeny.hotel.payments.infrastructure.itau

import com.zeny.hotel.payments.PaymentProviderEnvironment
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/**
 * O que o adaptador `ITAU` (E09 do M7) pede além de `zeny.payments.providers.itau` (as URLs da API e os prazos):
 *
 * - [sslBundle]: o nome do SSL bundle do Spring (`spring.ssl.bundle.pem.<nome>` ou `.jks.<nome>`) com o certificado de
 *   cliente e a chave que o Itaú emitiu para o mTLS, lidos de um Docker secret; sem o bundle, o adaptador responde
 *   `NOT_CONFIGURED` sem chamar nada. A confiança no servidor do Itaú é a do JDK, salvo se o bundle trouxer outra.
 * - [homologationTokenUrl] e [productionTokenUrl]: o token OAuth2 (`client_credentials`) de cada ambiente; sem a do
 *   ambiente da conexão, `NOT_CONFIGURED`. A de produção precisa ser `https`.
 * - [tokenRefreshMargin]: o token é renovado quando falta menos que isso para ele vencer (de 10 s a 10 min).
 *
 * As URLs ficam aqui, e não na configuração gravada, para a credencial nunca ir a um host escolhido pelo usuário.
 */
@ConfigurationProperties("zeny.payments.itau")
data class ItauProperties(
    val sslBundle: String = DEFAULT_SSL_BUNDLE,
    val homologationTokenUrl: URI? = null,
    val productionTokenUrl: URI? = null,
    val tokenRefreshMargin: Duration = DEFAULT_REFRESH_MARGIN,
) {
    init {
        require(sslBundle.isNotBlank()) { "zeny.payments.itau.ssl-bundle não pode ser vazio" }
        require(productionTokenUrl == null || productionTokenUrl.scheme.equals("https", ignoreCase = true)) {
            "zeny.payments.itau.production-token-url precisa ser https"
        }
        require(tokenRefreshMargin in MIN_REFRESH_MARGIN..MAX_REFRESH_MARGIN) {
            "zeny.payments.itau.token-refresh-margin vai de PT10S a PT10M"
        }
    }

    /** A URL do token no [environment]; `null` se não configurada. */
    fun tokenUrl(environment: PaymentProviderEnvironment): URI? =
        when (environment) {
            PaymentProviderEnvironment.HOMOLOGATION -> homologationTokenUrl
            PaymentProviderEnvironment.PRODUCTION -> productionTokenUrl
        }

    private companion object {
        const val DEFAULT_SSL_BUNDLE = "itau"
        val DEFAULT_REFRESH_MARGIN: Duration = Duration.ofSeconds(60)
        val MIN_REFRESH_MARGIN: Duration = Duration.ofSeconds(10)
        val MAX_REFRESH_MARGIN: Duration = Duration.ofMinutes(10)
    }
}
