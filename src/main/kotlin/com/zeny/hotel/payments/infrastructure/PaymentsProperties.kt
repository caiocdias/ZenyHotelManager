package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PixWebhooks
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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
 * - [requests]: o envio dos pedidos ao provedor (E14), com os padrões da FNRH.
 * - [pix]: a verificação das cobranças Pix (E02).
 */
@ConfigurationProperties("zeny.payments")
data class PaymentsProperties(
    val allowFakeProvider: Boolean = false,
    val pixProvider: String? = null,
    val cardProvider: String? = null,
    val providers: Map<String, Provider> = emptyMap(),
    val requests: Requests = Requests(),
    val pix: Pix = Pix(),
) {
    /**
     * A verificação das cobranças Pix (`zeny.payments.pix`, D5 da E02 do M7): o aviso do webhook de uma cobrança já
     * `EXPIRED` há no máximo [lateNoticeWindow] ainda dispara a consulta (paga no provedor, vira a divergência
     * `PAID_AFTER_EXPIRY`); mais velho que isso, é ignorado.
     */
    data class Pix(
        val lateNoticeWindow: Duration = Duration.ofDays(1),
    ) {
        init {
            require(!lateNoticeWindow.isNegative) { "zeny.payments.pix.late-notice-window não pode ser negativo" }
        }
    }

    /**
     * O envio dos pedidos ao provedor (`zeny.payments.requests`, D2 a D4 e D8 da E14 do M7): o job
     * `payments-requests-send` roda a cada [interval], depois de [initialDelay], com até [batchSize] pedidos por
     * rodada; a falha temporária espera `initialBackoff × 2^(n−1)` até [maxBackoff], e a [maxAttempts]-ésima vira
     * `FAILED`. O prazo de uma tomada é `connect-timeout + read-timeout` do provedor mais a [claimMargin].
     */
    data class Requests(
        val interval: Duration = Duration.ofMinutes(1),
        val initialDelay: Duration = Duration.ofMinutes(1),
        val batchSize: Int = 50,
        val maxAttempts: Int = 8,
        val initialBackoff: Duration = Duration.ofMinutes(1),
        val maxBackoff: Duration = Duration.ofHours(1),
        val claimMargin: Duration = DEFAULT_CLAIM_MARGIN,
    ) {
        // Recusa no boot o que quebraria a garantia da tomada (margem negativa encurta o prazo) ou desligaria o envio
        // em silêncio (lote ou tentativas não positivos).
        init {
            require(!claimMargin.isNegative) { "zeny.payments.requests.claim-margin não pode ser negativo" }
            require(batchSize > 0) { "zeny.payments.requests.batch-size precisa ser positivo" }
            require(maxAttempts > 0) { "zeny.payments.requests.max-attempts precisa ser positivo" }
            require(initialBackoff.isPositive) { "zeny.payments.requests.initial-backoff precisa ser positivo" }
            require(maxBackoff >= initialBackoff) {
                "zeny.payments.requests.max-backoff precisa ser ao menos o initial-backoff"
            }
        }
    }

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
        private val DEFAULT_CLAIM_MARGIN: Duration = Duration.ofSeconds(10)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentsProperties::class)
class PaymentsConfiguration {
    /** A política de retry dos pedidos ao provedor, de `zeny.payments.requests`. */
    @Bean
    fun paymentRetryPolicy(properties: PaymentsProperties): PaymentRetryPolicy =
        with(properties.requests) { PaymentRetryPolicy(maxAttempts, initialBackoff, maxBackoff) }

    /**
     * Onde rodam as verificações que o webhook Pix dispara (D5 da E02 do M7): [PIX_CHECK_THREADS] threads e fila de
     * [PIX_CHECK_QUEUE]; o excedente é recusado (`RejectedExecutionException`), e o [PixWebhooks] o deixa marcado
     * para o job. Bean com `defaultCandidate = false` (convenção da ARCHITECTURE §13, como o `endOfDayExecutor`): um
     * `Executor` comum no contexto tiraria o `applicationTaskExecutor` dos ouvintes assíncronos do Modulith. Quem o usa
     * pede pelo nome. As threads não herdam o contexto de segurança de quem enfileira: o que a verificação grava é do
     * ator sistema.
     */
    @Bean(name = [PixWebhooks.CHECKS_EXECUTOR], defaultCandidate = false, destroyMethod = "close")
    fun paymentsPixChecksExecutor(): Executor =
        ThreadPoolExecutor(
            PIX_CHECK_THREADS,
            PIX_CHECK_THREADS,
            0,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(PIX_CHECK_QUEUE),
            Thread
                .ofPlatform()
                .daemon()
                .name("payments-pix-check-", 0)
                .factory(),
            ThreadPoolExecutor.AbortPolicy(),
        )

    private companion object {
        const val PIX_CHECK_THREADS = 2
        const val PIX_CHECK_QUEUE = 50
    }
}
