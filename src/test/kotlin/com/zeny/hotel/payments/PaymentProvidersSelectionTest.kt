package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.infrastructure.ManualPaymentProvider
import com.zeny.hotel.payments.infrastructure.PaymentsConfiguration
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.payments.infrastructure.itau.ItauPixProvider
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.ssl.DefaultSslBundleRegistry
import org.springframework.boot.ssl.SslBundles
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.net.URI

/**
 * A seleção do provedor por propriedade e a trava do provedor falso (D8 e D9 da E01 do M7), num contexto mínimo: sem
 * `zeny.payments.allow-fake-provider=true` não há `FAKE_PSP`, e escolhê-lo derruba o boot; a seleção vale só para as
 * operações novas, e a devolução e a consulta vão pelo código de qualquer adaptador registrado.
 */
class PaymentProvidersSelectionTest {
    private val fake = PaymentProviderCode("FAKE_PSP")

    private val runner =
        ApplicationContextRunner()
            .withUserConfiguration(
                PaymentsConfiguration::class.java,
                PaymentProviders::class.java,
                IntegratedPaymentProviders::class.java,
                ManualPaymentProvider::class.java,
                FakePspPaymentProvider::class.java,
                ItauPixProvider::class.java,
            ).withBean(PaymentProviderConnectionSource::class.java, { PaymentProviderConnectionSource { null } })
            .withBean(SslBundles::class.java, { DefaultSslBundleRegistry() })
            .withBean(PaymentIntegrationLog::class.java, { mockk<PaymentIntegrationLog>() })

    @Test
    fun `without the lock there is no FAKE_PSP and the empty selection gives no pix provider`() {
        runner.run { context ->
            context.startupFailure.shouldBeNull()
            context.getBeansOfType(FakePspPaymentProvider::class.java).size shouldBe 0
            val providers = context.getBean(PaymentProviders::class.java)
            providers.pix().shouldBeNull()
            providers.card().shouldBeNull()
            providers.refunds(fake).shouldBeNull()
            providers.of(PaymentProviderCode.MANUAL).code shouldBe PaymentProviderCode.MANUAL
            context.getBean(IntegratedPaymentProviders::class.java).of(fake).shouldBeNull()
        }
    }

    @Test
    fun `pix charges go by the code of any registered adapter, outside the selection`() {
        runner.run { context ->
            context.getBean(PaymentProviders::class.java).pixCharges(fake).shouldBeNull()
        }
        runner.withPropertyValues("zeny.payments.allow-fake-provider=true").run { context ->
            val providers = context.getBean(PaymentProviders::class.java)
            providers.pix().shouldBeNull()
            providers.pixCharges(fake).shouldNotBeNull().code shouldBe fake
            providers.pixCharges(PaymentProviderCode.MANUAL).shouldBeNull()
        }
    }

    @Test
    fun `choosing FAKE_PSP without the lock stops the boot`() {
        runner.withPropertyValues("zeny.payments.pix-provider=FAKE_PSP").run { context ->
            val failure = context.startupFailure.shouldNotBeNull()
            generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() } shouldContain
                "pix-provider"
        }
    }

    @Test
    fun `with the lock FAKE_PSP is registered, refuses production, and refunds go by code outside the selection`() {
        runner.withPropertyValues("zeny.payments.allow-fake-provider=true").run { context ->
            context.startupFailure.shouldBeNull()
            val providers = context.getBean(PaymentProviders::class.java)
            providers.pix().shouldBeNull()
            providers.refunds(fake).shouldNotBeNull().code shouldBe fake
            providers.transactions(fake).shouldNotBeNull().code shouldBe fake
            providers.refunds(PaymentProviderCode.MANUAL).shouldBeNull()
            context
                .getBean(IntegratedPaymentProviders::class.java)
                .of(fake)
                .shouldNotBeNull()
                .allowsProduction shouldBe
                false
        }
    }

    @Test
    fun `with the lock the pix selection picks FAKE_PSP, and blank means none`() {
        runner
            .withPropertyValues("zeny.payments.allow-fake-provider=true", "zeny.payments.pix-provider=FAKE_PSP")
            .run { context ->
                context
                    .getBean(PaymentProviders::class.java)
                    .pix()
                    .shouldNotBeNull()
                    .code shouldBe fake
            }
        runner
            .withPropertyValues("zeny.payments.allow-fake-provider=true", "zeny.payments.pix-provider= ")
            .run { context -> context.getBean(PaymentProviders::class.java).pix().shouldBeNull() }
    }

    @Test
    fun `a selection with an unknown code, a malformed code or a provider without the capability stops the boot`() {
        val selections =
            listOf(
                "zeny.payments.pix-provider=NO_SUCH_PSP",
                "zeny.payments.pix-provider=fake psp",
                "zeny.payments.pix-provider=MANUAL",
                "zeny.payments.card-provider=MANUAL",
            )
        for (selection in selections) {
            runner.withPropertyValues("zeny.payments.allow-fake-provider=true", selection).run { context ->
                withClue(selection) { context.startupFailure.shouldNotBeNull() }
            }
        }
    }

    @Test
    fun `the gate can turn FAKE_PSP on by environment variables`() {
        val variables =
            mapOf(
                "ZENY_PAYMENTS_ALLOWFAKEPROVIDER" to "true",
                "ZENY_PAYMENTS_PIXPROVIDER" to "FAKE_PSP",
                "ZENY_PAYMENTS_PROVIDERS_FAKEPSP_HOMOLOGATIONURL" to "http://psp-mock:8080/psp/v2",
                "ZENY_PAYMENTS_PROVIDERS_FAKEPSP_READTIMEOUT" to "PT3S",
            )
        runner
            .withInitializer { context ->
                val sources = context.environment.propertySources
                val name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
                sources.replace(name, SystemEnvironmentPropertySource(name, variables))
                ConfigurationPropertySources.attach(context.environment)
            }.run { context ->
                context.startupFailure.shouldBeNull()
                context
                    .getBean(PaymentProviders::class.java)
                    .pix()
                    .shouldNotBeNull()
                    .code shouldBe fake
                val endpoint = context.getBean(PaymentsProperties::class.java).provider(fake).shouldNotBeNull()
                endpoint.homologationUrl shouldBe URI.create("http://psp-mock:8080/psp/v2")
                endpoint.readTimeout.seconds shouldBe 3
            }
    }

    @Test
    fun `ITAU is always registered, allowed in production, without webhook, and selectable for pix`() {
        val itau = PaymentProviderCode("ITAU")
        runner.withPropertyValues("zeny.payments.pix-provider=ITAU").run { context ->
            context.startupFailure.shouldBeNull()
            val providers = context.getBean(PaymentProviders::class.java)
            providers.pix().shouldNotBeNull().code shouldBe itau
            providers.refunds(itau).shouldNotBeNull().code shouldBe itau
            providers.transactions(itau).shouldNotBeNull().code shouldBe itau
            providers.terminals(itau).shouldBeNull()
            val integrated = context.getBean(IntegratedPaymentProviders::class.java).of(itau).shouldNotBeNull()
            integrated.allowsProduction shouldBe true
            integrated.acceptsWebhook shouldBe false
        }
    }

    @Test
    fun `a pix provider without webhook and the polling turned off stops the boot`() {
        runner
            .withPropertyValues("zeny.payments.pix-provider=ITAU", "zeny.payments.pix.polling-enabled=false")
            .run { context ->
                val failure = context.startupFailure.shouldNotBeNull()
                val messages =
                    generateSequence<Throwable>(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
                messages shouldContain "polling-enabled"
            }
        runner
            .withPropertyValues(
                "zeny.payments.allow-fake-provider=true",
                "zeny.payments.pix-provider=FAKE_PSP",
                "zeny.payments.pix.polling-enabled=false",
            ).run { context -> context.startupFailure.shouldBeNull() }
    }

    @Test
    fun `an http production URL for ITAU stops the boot`() {
        listOf(
            "zeny.payments.providers.itau.production-url=http://api.example/pix",
            "zeny.payments.itau.production-token-url=http://sts.example/token",
        ).forEach { property ->
            runner.withPropertyValues(property).run { context ->
                withClue(property) { context.startupFailure.shouldNotBeNull() }
            }
        }
    }
}
