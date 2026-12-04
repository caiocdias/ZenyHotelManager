package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.net.URI
import java.time.Duration
import java.util.UUID

/**
 * Marca de um adaptador de provedor integrado (D6 e D9 da E01 do M7): todo bean que a implementa ganha uma linha de
 * configuração (ambiente e credencial) e a API `/payment-providers/{code}/settings`. O `MANUAL` não a implementa. Um
 * adaptador com [allowsProduction] falso (o provedor falso) recusa o ambiente de produção.
 *
 * [acceptsWebhook] falso (o `ITAU`, E09) diz que o webhook do provedor não é recebido: ele chama o callback com mTLS
 * (padrão do BCB), que a cadeia do webhook não verifica. O segredo do webhook dele é recusado
 * (`422 PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED`), o caminho dele responde sempre `401`, e a confirmação vem só da
 * consulta pelo job; o boot recusa escolhê-lo para o Pix com `zeny.payments.pix.polling-enabled=false`.
 */
interface IntegratedPaymentProvider {
    val code: PaymentProviderCode

    val allowsProduction: Boolean

    val acceptsWebhook: Boolean get() = true
}

/** Os adaptadores integrados registrados, por código; código repetido impede o boot. */
@Component
class IntegratedPaymentProviders(
    providers: List<IntegratedPaymentProvider>,
) {
    private val byCode: Map<PaymentProviderCode, IntegratedPaymentProvider> =
        providers.groupBy { it.code }.mapValues { (code, found) ->
            check(found.size == 1) { "Provedor de pagamento integrado $code registrado ${found.size} vezes" }
            check(code != PaymentProviderCode.MANUAL) { "O MANUAL não é um provedor integrado" }
            found.single()
        }

    /** O adaptador do código; `null` se não há adaptador integrado com ele. */
    fun of(code: PaymentProviderCode): IntegratedPaymentProvider? = byCode[code]

    val codes: Set<PaymentProviderCode> get() = byCode.keys
}

/**
 * Como se conectar a um provedor integrado agora: a porta dos adaptadores para a configuração gravada (D6). Relê a
 * configuração a cada chamada, então um `PUT` ou uma limpeza valem na chamada seguinte.
 */
fun interface PaymentProviderConnectionSource {
    /** A conexão vigente do provedor, ou `null` se ele está desligado, sem credencial ou sem URL para o ambiente. */
    fun current(code: PaymentProviderCode): PaymentProviderConnection?
}

/** Os dados de conexão. O `toString` mostra só o [environment]: `clientId` e segredo nunca vão a log nem mensagem. */
data class PaymentProviderConnection(
    val environment: PaymentProviderEnvironment,
    val baseUrl: URI,
    val clientId: String,
    val clientSecret: String,
    val connectTimeout: Duration,
    val readTimeout: Duration,
) {
    override fun toString(): String = "PaymentProviderConnection(environment=$environment, baseUrl=$baseUrl)"
}

/** As linhas de configuração dos provedores integrados. */
interface PaymentProviderSettingsStore {
    /** A configuração do provedor na transação corrente; `null` se não há linha. */
    fun settings(code: PaymentProviderCode): PaymentProviderSettings?

    /**
     * Cria a linha inicial do provedor (versão 0, desligada, em homologação, sem credencial) se ela ainda não existe;
     * devolve `true` se criou. Idempotente, inclusive com dois boots ao mesmo tempo.
     */
    fun createIfAbsent(code: PaymentProviderCode): Boolean

    /** Grava na hora as mudanças pendentes, para a versão (o `ETag`) já valer na resposta. */
    fun flush()

    /** A credencial do webhook cujo segredo tem o SHA-256 [secretHash]; `null` se nenhuma (D5 da E02 do M7). */
    fun webhookCredential(secretHash: String): WebhookCredential?

    /** O provedor dono da credencial do webhook [credentialId]; `null` se ela não existe mais (trocada ou apagada). */
    fun webhookProviderOf(credentialId: UUID): PaymentProviderCode?
}

/**
 * A credencial do webhook de um provedor, como o realm a acha pelo hash do segredo: o [credentialId] (o id do
 * principal) e a [generation] (o carimbo). Sem o segredo nem o hash.
 */
data class WebhookCredential(
    val code: PaymentProviderCode,
    val credentialId: UUID,
    val generation: Long,
)

/** A conexão vigente: a configuração gravada, mais a URL do ambiente e os prazos em `zeny.payments.providers`. */
@Component
class SettingsPaymentProviderConnectionSource(
    private val store: PaymentProviderSettingsStore,
    private val properties: PaymentsProperties,
) : PaymentProviderConnectionSource {
    @Transactional(readOnly = true)
    override fun current(code: PaymentProviderCode): PaymentProviderConnection? {
        val settings = store.settings(code)?.takeIf { it.enabled }
        val endpoint = properties.provider(code)
        if (settings == null || endpoint == null) return null
        return connection(settings, endpoint)
    }

    // A tabela e o domínio impedem ligar sem credencial; a conferência só evita um NPE se alguém o burlar.
    private fun connection(
        settings: PaymentProviderSettings,
        endpoint: PaymentsProperties.Provider,
    ): PaymentProviderConnection? {
        val baseUrl = endpoint.url(settings.environment)
        val clientId = settings.clientId
        val clientSecret = settings.clientSecret
        return if (baseUrl != null && clientId != null && clientSecret != null) {
            PaymentProviderConnection(
                settings.environment,
                baseUrl,
                clientId,
                clientSecret,
                endpoint.connectTimeout,
                endpoint.readTimeout,
            )
        } else {
            null
        }
    }
}
