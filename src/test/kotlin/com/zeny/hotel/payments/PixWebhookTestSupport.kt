// O nome do arquivo diz o que ele reúne (o apoio dos testes do webhook), não só o executor síncrono.
@file:Suppress("MatchingDeclarationName")

package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestSupport
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.util.concurrent.Executor

/**
 * O executor das verificações disparadas pelo webhook, síncrono nos testes (`@TestBean` do
 * `paymentsPixChecksExecutor`): a verificação termina antes de a resposta `204` voltar. Como na thread do pool de
 * produção, ela roda **sem** o contexto de segurança da requisição (o principal do realm), que volta depois.
 */
object SynchronousPixChecks {
    const val BEAN = "paymentsPixChecksExecutor"
    const val FACTORY = "com.zeny.hotel.payments.SynchronousPixChecks#executor"

    @JvmStatic
    fun executor(): Executor =
        Executor { task ->
            val request = SecurityContextHolder.getContext()
            SecurityContextHolder.clearContext()
            try {
                task.run()
            } finally {
                SecurityContextHolder.setContext(request)
            }
        }
}

/** O caminho do webhook Pix do provedor [code]. */
fun pixWebhookPath(code: Any) = "/api/v1/payments/webhooks/$code/pix"

/** O caminho da geração do segredo do webhook do provedor [code]. */
fun webhookSecretPath(code: Any) = "/api/v1/payment-providers/$code/settings/webhook-secret"

/** Gera (pela API, como o administrador) um segredo novo do webhook do provedor [code] e o devolve. */
fun IamTestSupport.generateWebhookSecret(code: PaymentProviderCode): String {
    val settings = "/api/v1/payment-providers/$code/settings"
    val etag = call(HttpMethod.GET, settings, asAdmin()).getHeader(HttpHeaders.ETAG).shouldNotBeNull()
    val response = call(HttpMethod.POST, webhookSecretPath(code), asAdmin(), ifMatch = etag)
    withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
    return json(response)["secret"].asString()
}

/** Um aviso do webhook Pix com o [body] cru e o [token] (sem token, nenhum `Authorization`). */
fun MockMvc.pixWebhook(
    code: Any,
    token: String?,
    body: String,
): MockHttpServletResponse =
    post(pixWebhookPath(code)) {
        if (token != null) header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        contentType = MediaType.APPLICATION_JSON
        content = body
    }.andReturn().response

/** O corpo do webhook Pix no formato da API do BCB, com um item por [txids]. */
fun pixWebhookBody(vararg txids: String): String =
    txids.joinToString(",", prefix = """{"pix":[""", postfix = "]}") {
        """{"endToEndId":"E12345678202611211500abcdefghijk","txid":"$it","valor":"150.00",""" +
            """"horario":"2026-11-21T10:05:00.123Z","infoPagador":"pagamento"}"""
    }

/** Apaga o segredo do webhook de todos os provedores. */
fun JdbcClient.resetWebhookSecrets() {
    sql(
        "UPDATE payments.provider_settings SET webhook_secret_hash = NULL, webhook_credential_id = NULL, " +
            "webhook_secret_generation = 0",
    ).update()
}

private const val CREATED = 201
