package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.NotFoundException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Como está a integração com um provedor, no [environment] atual dele: [configured] diz se há `clientId` e segredo
 * gravados, e os instantes são os do último sucesso e da última falha **desse provedor nesse ambiente** (`null` sem
 * registro). [requests] conta os pedidos ao provedor por situação, em todos os ambientes (D8 da E14 do M7).
 */
data class PaymentProviderStatus(
    val configured: Boolean,
    val enabled: Boolean,
    val environment: PaymentProviderEnvironment,
    val lastSuccessAt: Instant?,
    val lastFailureAt: Instant?,
    val lastFailureOutcome: ProviderFailure?,
    val requests: ProviderRequestCounts,
)

/**
 * Lê o status de um provedor sem checar permissão: serve ao [PaymentProviderStatusService] (que checa) e às métricas.
 * Sem linha de configuração, o provedor está desligado e em homologação.
 */
@Component
class PaymentProviderStatusReader(
    private val store: PaymentProviderSettingsStore,
    private val history: PaymentIntegrationLog,
    private val requests: PaymentProviderRequestStore,
) {
    @Transactional(readOnly = true)
    fun read(code: PaymentProviderCode): PaymentProviderStatus {
        val settings = store.settings(code)
        val environment = settings?.environment ?: PaymentProviderEnvironment.HOMOLOGATION
        val failure = history.lastFailure(code, environment)
        return PaymentProviderStatus(
            configured = settings?.clientId != null && settings.clientSecret != null,
            enabled = settings?.enabled ?: false,
            environment = environment,
            lastSuccessAt = history.lastSuccessAt(code, environment),
            lastFailureAt = failure?.at,
            lastFailureOutcome = failure?.let { f -> ProviderFailure.entries.firstOrNull { it.name == f.outcome } },
            requests = requests.countByStatus(code),
        )
    }
}

/**
 * O status de um provedor integrado pela API: exige `payments.integration.manage` (conferida antes de procurar o
 * provedor). Código sem adaptador integrado, inclusive o `MANUAL`: `404 PAYMENT_PROVIDER_NOT_FOUND`.
 */
@Service
class PaymentProviderStatusService(
    private val reader: PaymentProviderStatusReader,
    private val providers: IntegratedPaymentProviders,
    private val authorization: Authorization,
) {
    @Transactional(readOnly = true)
    fun status(code: PaymentProviderCode): PaymentProviderStatus {
        authorization.require(PaymentsPermissions.INTEGRATION_MANAGE)
        if (providers.of(code) == null) {
            throw NotFoundException(
                PaymentsErrorCodes.PAYMENT_PROVIDER_NOT_FOUND,
                "Provedor de pagamento integrado não encontrado.",
            )
        }
        return reader.read(code)
    }
}
