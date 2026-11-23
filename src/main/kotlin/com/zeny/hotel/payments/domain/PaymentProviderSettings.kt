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

/**
 * A configuração de um provedor de pagamento integrado (D6 da E01 do M7): ambiente, `clientId`, segredo, ligado e
 * versão. Há uma linha por adaptador integrado registrado, criada no boot (versão 0, desligada, em homologação e sem
 * credencial) para o primeiro `PUT` ter `ETag`. O `clientId` e o segredo ficam cifrados no banco
 * (`EncryptedStringConverter`) e nunca vão a log, trilha nem `toString`. Mudam por [update] ou, para apagar a
 * credencial, por [clearCredentials].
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

    @Version
    var version: Long? = null
        protected set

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

    /** Apaga a credencial (`clientId` e segredo) e desliga o provedor. O [environment] não muda. */
    fun clearCredentials() {
        clientId = null
        clientSecret = null
        enabled = false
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
}
