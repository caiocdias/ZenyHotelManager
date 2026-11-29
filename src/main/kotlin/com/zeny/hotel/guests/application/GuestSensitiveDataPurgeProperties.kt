package com.zeny.hotel.guests.application

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import java.time.Duration

/** O que o expurgo dos dados sensíveis da FNRH faz (M8 E16, D-E16-7). */
enum class SensitiveDataPurgeMode {
    /** Não faz nada. */
    OFF,

    /** Conta o que expurgaria, sem travar nem escrever em nenhum perfil. */
    SIMULATE,

    /** Expurga de fato. */
    PURGE,
}

/**
 * Parâmetros do expurgo (`zeny.guests.sensitive-data-purge.*`, M8 E16): [mode]; [retention] (prazo da Q-07, depois do
 * último check-out ou da gravação do dado) e [fnrhHoldCap] (quanto a retenção `CAPPED` da FNRH ainda estende o prazo)
 * em dias inteiros e positivos; [interval] e [initialDelay] do job. Valor inválido impede o boot.
 */
@ConfigurationProperties("zeny.guests.sensitive-data-purge")
class GuestSensitiveDataPurgeProperties(
    val mode: SensitiveDataPurgeMode = SensitiveDataPurgeMode.SIMULATE,
    val retention: Duration = Duration.ofDays(DEFAULT_DAYS),
    val fnrhHoldCap: Duration = Duration.ofDays(DEFAULT_DAYS),
    val interval: Duration = Duration.ofDays(INTERVAL_DAYS),
    val initialDelay: Duration = Duration.ofMinutes(INITIAL_DELAY_MINUTES),
) {
    init {
        requireWholeDays("retention", retention)
        requireWholeDays("fnrh-hold-cap", fnrhHoldCap)
        require(interval.isPositive) { "zeny.guests.sensitive-data-purge.interval precisa ser positivo" }
        require(!initialDelay.isNegative) { "zeny.guests.sensitive-data-purge.initial-delay não pode ser negativo" }
    }

    private fun requireWholeDays(
        name: String,
        value: Duration,
    ) {
        require(value.isPositive && value.toMillis() % MILLIS_PER_DAY == 0L) {
            "zeny.guests.sensitive-data-purge.$name precisa ser positivo e em dias inteiros (como P30D)"
        }
    }

    private companion object {
        const val DEFAULT_DAYS = 30L
        const val INTERVAL_DAYS = 7L
        const val INITIAL_DELAY_MINUTES = 15L
        const val MILLIS_PER_DAY = 86_400_000L
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GuestSensitiveDataPurgeProperties::class)
class GuestSensitiveDataPurgeConfiguration
