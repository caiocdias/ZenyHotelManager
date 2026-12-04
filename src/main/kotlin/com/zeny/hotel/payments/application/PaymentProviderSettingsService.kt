package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.requireCurrentVersion
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * A configuração de um provedor como a API a mostra: sem o segredo nem o do webhook (só se existem). A [version] é o
 * `ETag`.
 */
data class PaymentProviderSettingsView(
    val code: PaymentProviderCode,
    val environment: PaymentProviderEnvironment,
    val clientId: String?,
    val secretSet: Boolean,
    val enabled: Boolean,
    val version: Long,
    val webhookSecretSet: Boolean,
) {
    override fun toString(): String =
        "PaymentProviderSettingsView(code=$code, environment=$environment, enabled=$enabled, version=$version)"
}

/**
 * O segredo do webhook recém-gerado (D5 da E02 do M7), devolvido uma única vez, e a [version] nova (o `ETag`). O
 * `toString` não mostra o segredo.
 */
data class GeneratedWebhookSecret(
    val secret: String,
    val version: Long,
) {
    override fun toString(): String = "GeneratedWebhookSecret(version=$version)"
}

/**
 * A troca da configuração como chega da API. [clientSecret] nulo mantém o atual. O `toString` não mostra `clientId`
 * nem segredo.
 */
data class PaymentProviderSettingsCommand(
    val environment: PaymentProviderEnvironment,
    val clientId: String?,
    val clientSecret: String?,
    val enabled: Boolean,
) {
    override fun toString(): String = "PaymentProviderSettingsCommand(environment=$environment, enabled=$enabled)"
}

/**
 * A configuração de cada provedor integrado pela API (D6 e D7 da E01 do M7): consultar e editar exigem
 * `payments.settings.manage` (conferida antes de procurar o provedor); a edição pede a versão da última leitura
 * (`If-Match`) e passa pela trilha, que não recebe `clientId` nem segredo. Código sem adaptador integrado, inclusive o
 * `MANUAL`: `404 PAYMENT_PROVIDER_NOT_FOUND`.
 */
@Service
class PaymentProviderSettingsService(
    private val store: PaymentProviderSettingsStore,
    private val providers: IntegratedPaymentProviders,
    private val authorization: Authorization,
    private val audit: AuditContext,
) {
    @Transactional(readOnly = true)
    fun settings(code: PaymentProviderCode): PaymentProviderSettingsView {
        authorization.require(PaymentsPermissions.SETTINGS_MANAGE)
        return settingsOf(code).view()
    }

    @Audited(PaymentsAudit.UPDATE_PROVIDER_SETTINGS)
    @Transactional
    fun update(
        code: PaymentProviderCode,
        expectedVersion: Long,
        command: PaymentProviderSettingsCommand,
    ): PaymentProviderSettingsView {
        authorization.require(PaymentsPermissions.SETTINGS_MANAGE)
        val provider = providers.of(code) ?: throw notFound()
        val settings = settingsOf(code)
        requireCurrentVersion(expectedVersion, checkNotNull(settings.version))
        audit.track(PaymentsAudit.PROVIDER_SETTINGS, code.value) { settings.auditState() }
        settings.update(
            command.environment,
            command.clientId,
            command.clientSecret,
            command.enabled,
            provider.allowsProduction,
        )
        store.flush()
        return settings.view()
    }

    /**
     * Apaga o `clientId` e o segredo e desliga o provedor, mantendo o ambiente. Sobre uma configuração já vazia e
     * desligada nada muda: a versão fica e a trilha descarta a entrada.
     */
    @Audited(PaymentsAudit.CLEAR_PROVIDER_CREDENTIALS)
    @Transactional
    fun clearCredentials(
        code: PaymentProviderCode,
        expectedVersion: Long,
    ): PaymentProviderSettingsView {
        authorization.require(PaymentsPermissions.SETTINGS_MANAGE)
        val settings = settingsOf(code)
        requireCurrentVersion(expectedVersion, checkNotNull(settings.version))
        audit.track(PaymentsAudit.PROVIDER_SETTINGS, code.value) { settings.auditState() }
        settings.clearCredentials()
        store.flush()
        return settings.view()
    }

    /**
     * Gera um segredo novo do webhook do provedor (D5 da E02 do M7), que invalida o anterior; pede a versão da última
     * leitura. Só o hash fica gravado; a trilha registra só que há segredo (e a versão), nunca o segredo nem o hash.
     * Provedor sem webhook (`IntegratedPaymentProvider.acceptsWebhook` falso): `422`.
     */
    @Audited(PaymentsAudit.GENERATE_WEBHOOK_SECRET)
    @Transactional
    fun generateWebhookSecret(
        code: PaymentProviderCode,
        expectedVersion: Long,
    ): GeneratedWebhookSecret {
        authorization.require(PaymentsPermissions.SETTINGS_MANAGE)
        val settings = settingsOf(code)
        if (providers.of(code)?.acceptsWebhook == false) {
            throw BusinessRuleException(
                PaymentsErrorCodes.PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED,
                "O provedor não recebe webhook; a confirmação vem só da consulta.",
            )
        }
        requireCurrentVersion(expectedVersion, checkNotNull(settings.version))
        audit.track(PaymentsAudit.PROVIDER_SETTINGS, code.value) { settings.auditState() }
        val secret = settings.newWebhookSecret()
        store.flush()
        return GeneratedWebhookSecret(secret, checkNotNull(settings.version))
    }

    private fun settingsOf(code: PaymentProviderCode): PaymentProviderSettings {
        if (providers.of(code) == null) throw notFound()
        // O inicializador cria a linha de todo adaptador integrado no boot.
        return checkNotNull(store.settings(code)) { "A configuração do provedor $code não foi criada no boot" }
    }

    private fun notFound() =
        NotFoundException(
            PaymentsErrorCodes.PAYMENT_PROVIDER_NOT_FOUND,
            "Provedor de pagamento integrado não encontrado.",
        )

    private fun PaymentProviderSettings.view() =
        PaymentProviderSettingsView(
            code = code,
            environment = environment,
            clientId = clientId,
            secretSet = !clientSecret.isNullOrEmpty(),
            enabled = enabled,
            version = checkNotNull(version),
            webhookSecretSet = webhookSecretSet,
        )
}

/**
 * Cria, no boot, a linha de configuração (versão 0, desligada, em homologação, sem credencial) de cada adaptador
 * integrado registrado que ainda não a tem (D6). Idempotente: num segundo boot não cria nem muda nada. A linha inicial
 * não vai à trilha, como a semente da migração da FNRH: não há ator nem configuração, só o lugar dela.
 */
@Component
class PaymentProviderSettingsInitializer(
    private val store: PaymentProviderSettingsStore,
    private val providers: IntegratedPaymentProviders,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Devolve os códigos cujas linhas criou. */
    fun ensureInitialized(): Set<PaymentProviderCode> =
        providers.codes
            .sortedBy { it.value }
            .filter { store.createIfAbsent(it) }
            .toSet()
            .also { created ->
                if (created.isNotEmpty()) log.info("Configuração criada para os provedores de pagamento {}", created)
            }
}
