package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.PaymentProviderSettingsInitializer
import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.application.WebhookCredential
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.util.UUID

interface PaymentProviderSettingsJpaRepository : JpaRepository<PaymentProviderSettings, String>

/** As linhas de configuração dos provedores: a leitura por JPA, na transação corrente, e a criação inicial por SQL. */
@Component
class JpaPaymentProviderSettingsStore(
    private val settings: PaymentProviderSettingsJpaRepository,
    private val jdbc: JdbcClient,
) : PaymentProviderSettingsStore {
    override fun settings(code: PaymentProviderCode): PaymentProviderSettings? =
        settings.findById(code.value).orElse(null)

    // ON CONFLICT: dois boots ao mesmo tempo não falham, e uma linha existente nunca muda.
    override fun createIfAbsent(code: PaymentProviderCode): Boolean =
        jdbc
            .sql(
                "INSERT INTO payments.provider_settings (code, environment, enabled, version) " +
                    "VALUES (:code, 'HOMOLOGATION', FALSE, 0) ON CONFLICT (code) DO NOTHING",
            ).param("code", code.value)
            .update() == 1

    override fun flush() = settings.flush()

    // Por SQL, fora da sessão JPA: o realm consulta antes de qualquer transação, e o índice único acha a linha.
    override fun webhookCredential(secretHash: String): WebhookCredential? =
        jdbc
            .sql(
                "SELECT code, webhook_credential_id, webhook_secret_generation FROM payments.provider_settings " +
                    "WHERE webhook_secret_hash = :hash",
            ).param("hash", secretHash)
            .query { rs, _ ->
                WebhookCredential(
                    PaymentProviderCode(rs.getString("code")),
                    checkNotNull(rs.getObject("webhook_credential_id", UUID::class.java)),
                    rs.getLong("webhook_secret_generation"),
                )
            }.optional()
            .orElse(null)

    override fun webhookProviderOf(credentialId: UUID): PaymentProviderCode? =
        jdbc
            .sql("SELECT code FROM payments.provider_settings WHERE webhook_credential_id = :id")
            .param("id", credentialId)
            .query(String::class.java)
            .optional()
            .orElse(null)
            ?.let(::PaymentProviderCode)
}

/** No boot, cria a linha de configuração de cada provedor integrado que ainda não a tem. Falha impede a partida. */
@Component
class PaymentProviderSettingsStartupRunner(
    private val initializer: PaymentProviderSettingsInitializer,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        initializer.ensureInitialized()
    }
}
