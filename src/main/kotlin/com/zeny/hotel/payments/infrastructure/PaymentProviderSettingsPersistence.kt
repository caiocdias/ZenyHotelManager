package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.PaymentProviderSettingsInitializer
import com.zeny.hotel.payments.application.PaymentProviderSettingsStore
import com.zeny.hotel.payments.domain.PaymentProviderSettings
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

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
