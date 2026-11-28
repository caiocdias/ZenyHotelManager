package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.infrastructure.ManualPaymentProvider
import com.zeny.hotel.payments.infrastructure.PaymentsConfiguration
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/**
 * `terminals(code)` acha o adaptador de terminal pelo código, escolhido ou não (D3 da E18 do M7); `card()` segue a
 * seleção `zeny.payments.card-provider`, que vale só para as operações novas.
 */
class TerminalProvidersSelectionTest {
    private val fake = PaymentProviderCode("FAKE_PSP")

    private val runner =
        ApplicationContextRunner()
            .withUserConfiguration(
                PaymentsConfiguration::class.java,
                PaymentProviders::class.java,
                IntegratedPaymentProviders::class.java,
                ManualPaymentProvider::class.java,
                FakePspPaymentProvider::class.java,
            ).withBean(PaymentProviderConnectionSource::class.java, { PaymentProviderConnectionSource { null } })
            .withBean(PaymentIntegrationLog::class.java, { mockk<PaymentIntegrationLog>() })

    @Test
    fun `without the lock there is no terminal adapter`() {
        runner.run { context ->
            val providers = context.getBean(PaymentProviders::class.java)
            providers.terminals(fake).shouldBeNull()
            providers.card().shouldBeNull()
        }
    }

    @Test
    fun `terminals finds the adapter by code outside the selection and card follows the selection`() {
        runner.withPropertyValues("zeny.payments.allow-fake-provider=true").run { context ->
            val providers = context.getBean(PaymentProviders::class.java)
            providers.card().shouldBeNull()
            providers.terminals(fake).shouldNotBeNull().code shouldBe fake
            providers.terminals(PaymentProviderCode.MANUAL).shouldBeNull()
        }
        runner
            .withPropertyValues("zeny.payments.allow-fake-provider=true", "zeny.payments.card-provider=FAKE_PSP")
            .run { context ->
                context.startupFailure.shouldBeNull()
                val providers = context.getBean(PaymentProviders::class.java)
                providers.card().shouldNotBeNull().code shouldBe fake
                providers.terminals(fake).shouldNotBeNull().code shouldBe fake
            }
    }

    @Test
    fun `choosing a card provider without the terminal capability stops the boot`() {
        runner
            .withPropertyValues("zeny.payments.allow-fake-provider=true", "zeny.payments.card-provider=MANUAL")
            .run { context -> context.startupFailure.shouldNotBeNull() }
    }
}
