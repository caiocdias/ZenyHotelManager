package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.EncryptedStringConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

/**
 * A configuração de um provedor de pagamento integrado (D6 da E01 do M7): ambiente, `clientId`, segredo, ligado e
 * versão. Há uma linha por adaptador integrado registrado, criada no boot (versão 0, desligada, em homologação e sem
 * credencial) para o primeiro `PUT` ter `ETag`. O `clientId` e o segredo ficam cifrados no banco
 * (`EncryptedStringConverter`) e nunca vão a log, trilha nem `toString`. Mudam por [update] ou, para apagar a
 * credencial, por [clearCredentials].
 *
 * O segredo do webhook (D5 da E02 do M7) é gerado aqui ([newWebhookSecret]) e só o SHA-256 dele fica gravado
 * ([webhookSecretHash], único entre os provedores), com um [webhookCredentialId] novo a cada geração e o contador
 * [webhookSecretGeneration]. O segredo em claro só existe no retorno da geração.
 */
@Entity
@Table(name = "provider_settings", schema = "payments")
class PaymentProviderSettings private constructor(
    @Id
    @Column(name = "code")
    private val codeValue: String,
) {
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var environment: PaymentProviderEnvironment = PaymentProviderEnvironment.HOMOLOGATION
        protected set

    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "client_id")
    var clientId: String? = null
        protected set

    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "client_secret")
    var clientSecret: String? = null
        protected set

    @Column(nullable = false)
    var enabled: Boolean = false
        protected set

    @Column(name = "webhook_secret_hash")
    var webhookSecretHash: String? = null
        protected set

    /** O id da credencial do webhook: o id do principal do realm; novo a cada geração. */
    @Column(name = "webhook_credential_id")
    var webhookCredentialId: UUID? = null
        protected set

    @Column(name = "webhook_secret_generation", nullable = false)
    var webhookSecretGeneration: Long = 0
        protected set

    @Version
    var version: Long? = null
        protected set

    val webhookSecretSet: Boolean get() = webhookSecretHash != null

    val code: PaymentProviderCode get() = PaymentProviderCode(codeValue)

    /**
     * Troca a configuração. [clientSecret] nulo mantém o atual; [environment] fora do que o adaptador aceita
     * ([productionAllowed]) é recusado; trocar de ambiente exige um [clientSecret] novo; ligar ([enabled]) exige
     * `clientId` e segredo. Nada muda se uma regra falha.
     */
    fun update(
        environment: PaymentProviderEnvironment,
        clientId: String?,
        clientSecret: String?,
        enabled: Boolean,
        productionAllowed: Boolean,
    ) {
        requireAllowed(environment, productionAllowed)
        if (environment != this.environment && clientSecret == null) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE,
                "Para trocar de ambiente, informe o segredo de novo.",
            )
        }
        val newClientId = clientId?.trim()?.ifEmpty { null }
        val newSecret = clientSecret ?: this.clientSecret
        if (enabled && (newClientId == null || newSecret.isNullOrEmpty())) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_PROVIDER_SETTINGS_INCOMPLETE,
                "Para ligar o provedor, informe o clientId e o segredo.",
            )
        }
        this.environment = environment
        this.clientId = newClientId
        this.clientSecret = newSecret
        this.enabled = enabled
    }

    /**
     * Apaga a credencial (`clientId`, segredo e o segredo do webhook) e desliga o provedor. O [environment] e o
     * [webhookSecretGeneration] não mudam.
     */
    fun clearCredentials() {
        clientId = null
        clientSecret = null
        enabled = false
        webhookSecretHash = null
        webhookCredentialId = null
    }

    /**
     * Gera um segredo novo do webhook, que invalida o anterior: grava só o hash dele, um [webhookCredentialId] novo e
     * soma 1 em [webhookSecretGeneration]. Devolve o segredo em claro, que não se recupera depois.
     */
    fun newWebhookSecret(): String {
        val bytes = ByteArray(WEBHOOK_SECRET_BYTES).also(random::nextBytes)
        val secret = WEBHOOK_SECRET_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        webhookSecretHash = webhookSecretHashOf(secret)
        webhookCredentialId = UUID.randomUUID()
        webhookSecretGeneration += 1
        return secret
    }

    private fun requireAllowed(
        environment: PaymentProviderEnvironment,
        productionAllowed: Boolean,
    ) {
        if (environment == PaymentProviderEnvironment.PRODUCTION && !productionAllowed) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED,
                "Este provedor não aceita o ambiente de produção.",
            )
        }
    }

    override fun toString(): String =
        "PaymentProviderSettings(code=$codeValue, environment=$environment, enabled=$enabled)"

    companion object {
        /** O prefixo do segredo do webhook, que o realm confere sem consultar o banco. */
        const val WEBHOOK_SECRET_PREFIX = "zpw_"

        private const val WEBHOOK_SECRET_BYTES = 32
        private val random = SecureRandom()

        /** O SHA-256 do segredo do webhook em hex minúsculo (64 caracteres), como fica gravado. */
        fun webhookSecretHashOf(secret: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8)))
    }
}
