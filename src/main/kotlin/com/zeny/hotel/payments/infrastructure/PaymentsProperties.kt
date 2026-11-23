package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.time.Duration

/**
 * Parâmetros dos pagamentos integrados (`zeny.payments`, D6, D8 e D9 da E01 do M7).
 *
 * - [allowFakeProvider]: a trava do provedor falso (`FAKE_PSP`); sem ela, o bean dele não existe. Os perfis `local` e
 *   `prod` trazem `false`; só o ambiente do gate e os testes ligam.
 * - [pixProvider] e [cardProvider]: o código do provedor escolhido para as cobranças Pix e para o cartão integrado,
 *   que valem só para as operações novas. Vazios: nenhum.
 * - [providers]: a URL de cada ambiente e os prazos de cada provedor integrado, pela chave do código em minúsculas e
 *   com hífen (`zeny.payments.providers.fake-psp.homologation-url`). As URLs ficam aqui, e não na configuração
 *   gravada, para a credencial nunca ir a um host escolhido pelo usuário.
 */
@ConfigurationProperties("zeny.payments")
data class PaymentsProperties(
    val allowFakeProvider: Boolean = false,
    val pixProvider: String? = null,
    val cardProvider: String? = null,
    val providers: Map<String, Provider> = emptyMap(),
) {
    /** Os endereços e os prazos de um provedor. Uma URL ausente deixa o provedor sem conexão naquele ambiente. */
    data class Provider(
        val homologationUrl: URI? = null,
        val productionUrl: URI? = null,
        val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        val readTimeout: Duration = DEFAULT_READ_TIMEOUT,
    ) {
        fun url(environment: PaymentProviderEnvironment): URI? =
            when (environment) {
                PaymentProviderEnvironment.HOMOLOGATION -> homologationUrl
                PaymentProviderEnvironment.PRODUCTION -> productionUrl
            }
    }

    /**
     * Os parâmetros do provedor. A chave casa sem diferenciar maiúsculas nem separadores, porque o Spring tira o `_`
     * de uma chave de mapa fora de colchetes: `fake-psp`, `[FAKE_PSP]` e `fakepsp` valem para o `FAKE_PSP`.
     */
    fun provider(code: PaymentProviderCode): Provider? {
        val wanted = normalized(code.value)
        return providers.entries.firstOrNull { normalized(it.key) == wanted }?.value
    }

    private fun normalized(key: String) = key.lowercase().filter { it.isLetterOrDigit() }

    companion object {
        private val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val DEFAULT_READ_TIMEOUT: Duration = Duration.ofSeconds(20)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentsProperties::class)
class PaymentsConfiguration
