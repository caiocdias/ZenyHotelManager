package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviderStatus
import com.zeny.hotel.payments.application.PaymentProviderStatusReader
import com.zeny.hotel.payments.application.ProviderRequestCounts
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * As métricas `zeny.payments.provider.*` (D10 da E01 do M7; nenhum `HealthIndicator`): por provedor integrado
 * registrado (tag `provider`), os gauges do último sucesso e da última falha (época em segundos, no ambiente atual
 * dele, `NaN` sem registro) e `zeny.payments.provider.configured` (0 ou 1), lidos do banco a cada raspagem, como o
 * status. O contador `zeny.payments.provider.calls` é incrementado pelo [JdbcPaymentIntegrationLog], a cada chamada.
 * Não dependem do hotel: sem registro, nenhum log. Uma leitura que falha dá `NaN` e loga só a classe, nunca derruba a
 * raspagem.
 */
@Component
class PaymentsMetrics(
    private val reader: ObjectProvider<PaymentProviderStatusReader>,
    private val providers: IntegratedPaymentProviders,
) : MeterBinder {
    override fun bindTo(registry: MeterRegistry) {
        for (code in providers.codes) {
            gauge(registry, code, LAST_SUCCESS, "Época do último sucesso do provedor (ambiente atual).") {
                it.lastSuccessAt.epoch()
            }
            gauge(registry, code, LAST_FAILURE, "Época da última falha do provedor (ambiente atual).") {
                it.lastFailureAt.epoch()
            }
            Gauge
                .builder(CONFIGURED) { read(code)?.let { if (it.configured) 1.0 else 0.0 } ?: Double.NaN }
                .tag(PROVIDER, code.value)
                .description("1 se o provedor tem clientId e segredo gravados.")
                .register(registry)
        }
    }

    private fun gauge(
        registry: MeterRegistry,
        code: PaymentProviderCode,
        name: String,
        description: String,
        value: (PaymentProviderStatus) -> Double,
    ) {
        Gauge
            .builder(name) { read(code)?.let(value) ?: Double.NaN }
            .tag(PROVIDER, code.value)
            .baseUnit("seconds")
            .description(description)
            .register(registry)
    }

    private fun read(code: PaymentProviderCode): PaymentProviderStatus? =
        try {
            reader.getObject().read(code)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            log.warn("Pagamentos {}: a leitura das métricas falhou ({})", code, e.javaClass.simpleName)
            null
        }

    private fun Instant?.epoch(): Double = this?.epochSecond?.toDouble() ?: Double.NaN

    companion object {
        const val CALLS = "zeny.payments.provider.calls"
        const val LAST_SUCCESS = "zeny.payments.provider.last.success"
        const val LAST_FAILURE = "zeny.payments.provider.last.failure"
        const val CONFIGURED = "zeny.payments.provider.configured"
        private const val PROVIDER = "provider"
        private val log = LoggerFactory.getLogger(PaymentsMetrics::class.java)
    }
}

/**
 * O gauge `zeny.payments.provider.requests` (D8 da E14 do M7), por provedor integrado registrado (tag `provider`) e
 * situação (tag `status`: `pending`, `sent`, `failed`, `dismissed` e `in_flight`, os pendentes ou parados com a
 * marca de escrita em curso): cada série lê a contagem agregada do provedor no banco a cada raspagem, `0` sem
 * linhas. Uma leitura que falha dá `NaN` e loga só a classe, nunca derruba a raspagem. Fica à parte do
 * [PaymentsMetrics] porque lê da fila de pedidos, não do status.
 *
 * **A série `in_flight` não é uma situação:** ela conta de novo pedidos que já estão em `pending` ou `failed`. Um
 * `sum by (provider)` sobre todas as séries conta esses pedidos em dobro; para o total, some só `pending`, `sent`,
 * `failed` e `dismissed` (decisão da E14: o nome fica, a sobreposição é documentada).
 */
@Component
class PaymentRequestMetrics(
    private val store: ObjectProvider<PaymentProviderRequestStore>,
    private val providers: IntegratedPaymentProviders,
) : MeterBinder {
    override fun bindTo(registry: MeterRegistry) {
        for (code in providers.codes) {
            SERIES.forEach { (status, count) ->
                Gauge
                    .builder(REQUESTS) { read(code)?.let(count)?.toDouble() ?: Double.NaN }
                    .tag(PROVIDER, code.value)
                    .tag(STATUS, status)
                    .description("Pedidos de escrita ao provedor na situação.")
                    .register(registry)
            }
        }
    }

    private fun read(code: PaymentProviderCode): ProviderRequestCounts? =
        try {
            store.getObject().countByStatus(code)
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            log.warn("Pagamentos {}: a contagem dos pedidos falhou ({})", code, e.javaClass.simpleName)
            null
        }

    companion object {
        const val REQUESTS = "zeny.payments.provider.requests"
        private const val PROVIDER = "provider"
        private const val STATUS = "status"
        private val SERIES: List<Pair<String, (ProviderRequestCounts) -> Long>> =
            listOf(
                "pending" to { it.pending },
                "sent" to { it.sent },
                "failed" to { it.failed },
                "dismissed" to { it.dismissed },
                "in_flight" to { it.inFlight },
            )
        private val log = LoggerFactory.getLogger(PaymentRequestMetrics::class.java)
    }
}
