package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/**
 * Dois adaptadores integrados só de teste (D6 e D9 da E01 do M7): o [TEST_PSP], que recusa o ambiente de produção
 * (`allowsProduction = false`, como o `FAKE_PSP`), e o [TEST_ACQUIRER], que o aceita. Não falam com ninguém: servem só
 * para o inicializador criar as linhas de configuração e para a API e a conexão serem exercitadas. As URLs de cada
 * ambiente vêm de [PROPERTIES], que a classe de teste declara no `@TestPropertySource`.
 */
@TestConfiguration(proxyBeanMethods = false)
class IntegratedProvidersTestConfiguration {
    @Bean
    fun testPspProvider(): IntegratedPaymentProvider = TestIntegratedProvider(TEST_PSP, allowsProduction = false)

    @Bean
    fun testAcquirerProvider(): IntegratedPaymentProvider =
        TestIntegratedProvider(TEST_ACQUIRER, allowsProduction = true)

    private class TestIntegratedProvider(
        override val code: PaymentProviderCode,
        override val allowsProduction: Boolean,
    ) : IntegratedPaymentProvider

    companion object {
        val TEST_PSP = PaymentProviderCode("TEST_PSP")
        val TEST_ACQUIRER = PaymentProviderCode("TEST_ACQUIRER")

        const val PSP_HOMOLOGATION_URL = "https://hom.psp.test/v2"
        const val ACQUIRER_HOMOLOGATION_URL = "https://hom.acquirer.test/api"
        const val ACQUIRER_PRODUCTION_URL = "https://acquirer.test/api"

        const val PSP_HOMOLOGATION = "zeny.payments.providers.test-psp.homologation-url=$PSP_HOMOLOGATION_URL"
        const val ACQUIRER_HOMOLOGATION =
            "zeny.payments.providers.test-acquirer.homologation-url=$ACQUIRER_HOMOLOGATION_URL"
        const val ACQUIRER_PRODUCTION = "zeny.payments.providers.test-acquirer.production-url=$ACQUIRER_PRODUCTION_URL"
        const val ACQUIRER_READ_TIMEOUT = "zeny.payments.providers.test-acquirer.read-timeout=PT7S"
    }
}
