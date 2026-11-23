package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestSupport
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * Base dos testes de integração que falam com o `FAKE_PSP`: liga a trava do falso e aponta as duas URLs dele para o
 * [FakePspTestServer] (porta dinâmica). As subclasses compartilham o mesmo contexto quando declaram as mesmas anotações
 * (`@IntegrationTest` e o mesmo `@Import`), porque o método de propriedades é um só, o desta base.
 */
@Suppress("UtilityClassWithPublicConstructor", "AbstractClassCanBeInterface") // o método de propriedades é herdado
abstract class FakePspIntegrationTest {
    companion object {
        /** A trava do falso, para as classes que só precisam do bean dele (sem falar com o servidor). */
        const val ALLOW_FAKE = "zeny.payments.allow-fake-provider=true"
        val FAKE_PSP = PaymentProviderCode("FAKE_PSP")

        @JvmStatic
        @DynamicPropertySource
        fun fakePspProperties(registry: DynamicPropertyRegistry) {
            registry.add("zeny.payments.allow-fake-provider") { "true" }
            registry.add("zeny.payments.providers.fake-psp.homologation-url") { FakePspTestServer.baseUrl }
            registry.add("zeny.payments.providers.fake-psp.production-url") { FakePspTestServer.baseUrl }
        }
    }
}

/** Liga o `FAKE_PSP` (pela API, como o administrador) com a credencial do [FakePspTestServer], em homologação. */
fun IamTestSupport.enableFakePsp() {
    val path = "/api/v1/payment-providers/FAKE_PSP/settings"
    val etag = call(HttpMethod.GET, path, asAdmin()).getHeader(HttpHeaders.ETAG).shouldNotBeNull()
    val body =
        mapOf(
            "environment" to "HOMOLOGATION",
            "clientId" to FakePspTestServer.CLIENT_ID,
            "clientSecret" to FakePspTestServer.CLIENT_SECRET,
            "enabled" to true,
        )
    call(HttpMethod.PUT, path, asAdmin(), body, ifMatch = etag).status shouldBe 200
}

/** Devolve a configuração do `FAKE_PSP` ao estado inicial (desligado, em homologação, sem credencial). */
fun JdbcClient.resetFakePspSettings() {
    sql(
        "UPDATE payments.provider_settings SET environment = 'HOMOLOGATION', client_id = NULL, client_secret = NULL, " +
            "enabled = FALSE WHERE code = 'FAKE_PSP'",
    ).update()
}
