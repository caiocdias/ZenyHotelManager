package com.zeny.hotel.endofday

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

/** O contexto das etapas reais ([EndOfDayRealStepsTestConfiguration]) mais a [CardExpiryReadProbe]. */
@TestConfiguration(proxyBeanMethods = false)
@Import(EndOfDayRealStepsTestConfiguration::class)
@Suppress("UtilityClassWithPublicConstructor") // configuração do Spring, com o @Bean estático no companion
class CardPreAuthorizationsStepTestConfiguration {
    companion object {
        /** Estático: um pós-processador de beans existe antes dos beans que ele processa. */
        @JvmStatic
        @Bean
        fun cardExpiryReadProbe(): CardExpiryReadProbe = CardExpiryReadProbe()
    }
}
