package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.MappingBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.any
import com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.github.tomakehurst.wiremock.verification.LoggedRequest
import java.util.Base64

/**
 * Um PSP de mentira (WireMock) que fala o protocolo mínimo do `FAKE_PSP` (D9 da E01 do M7), inspirado na API Pix do
 * BCB: `PUT`/`GET /cob/{txid}` e `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, com `Authorization: Bearer` de [CLIENT_ID] e
 * [CLIENT_SECRET]. Um servidor por JVM, zerado por teste ([reset]); aponte a conexão para [baseUrl].
 */
object FakePspTestServer {
    const val BASE_PATH = "/psp/v2"
    const val CLIENT_ID = "fake-client-Marcador-7731"
    const val CLIENT_SECRET = "fake-secret-Marcador-4402"

    val server: WireMockServer = WireMockServer(options().dynamicPort()).also { it.start() }

    val baseUrl: String get() = "http://localhost:${server.port()}$BASE_PATH"

    /** `Bearer` + Base64 URL-safe, sem preenchimento, de `clientId:clientSecret`. */
    val bearer: String
        get() =
            "Bearer " +
                Base64.getUrlEncoder().withoutPadding().encodeToString("$CLIENT_ID:$CLIENT_SECRET".toByteArray())

    @Volatile
    private var longestDelayMs = 0

    /** Zera pedidos e stubs, esperando antes os atrasos pendentes (o WireMock só registra o pedido ao fim deles). */
    fun reset() {
        if (longestDelayMs > 0) {
            Thread.sleep(longestDelayMs + SETTLE_MS)
            longestDelayMs = 0
        }
        server.resetAll()
    }

    private fun MappingBuilder.authorized(): MappingBuilder = withHeader("Authorization", equalTo(bearer))

    /** `PUT /cob/{txid}`: `201` com a cobrança `ATIVA` de [amount]. [body] sobrepõe a resposta. */
    fun stubCreateCharge(
        txid: String,
        amount: String,
        body: String? = null,
    ) {
        server.stubFor(
            put(urlEqualTo("$BASE_PATH/cob/$txid"))
                .authorized()
                .willReturn(json(CREATED, body ?: charge(txid, "ATIVA", amount))),
        )
    }

    /** `GET /cob/{txid}`: `200` com [body]. */
    fun stubCharge(
        txid: String,
        body: String,
    ) {
        server.stubFor(get(urlEqualTo("$BASE_PATH/cob/$txid")).authorized().willReturn(json(OK, body)))
    }

    /** `PUT /pix/{e2eid}/devolucao/{id}`: `201` com [body]. */
    fun stubRefund(
        endToEndId: String,
        refundId: String,
        body: String,
    ) {
        server.stubFor(
            put(urlEqualTo("$BASE_PATH/pix/$endToEndId/devolucao/$refundId"))
                .authorized()
                .willReturn(json(CREATED, body)),
        )
    }

    /** `GET /pix/{e2eid}/devolucao/{id}`: `200` com [body]. */
    fun stubRefundStatus(
        endToEndId: String,
        refundId: String,
        body: String,
    ) {
        server.stubFor(
            get(urlEqualTo("$BASE_PATH/pix/$endToEndId/devolucao/$refundId")).authorized().willReturn(json(OK, body)),
        )
    }

    /** Responde [status] e [body] a qualquer pedido, depois de [delayMs]. */
    fun stubAny(
        status: Int,
        body: String = "",
        delayMs: Int = 0,
    ) {
        longestDelayMs = maxOf(longestDelayMs, delayMs)
        server.stubFor(any(anyUrl()).willReturn(json(status, body).withFixedDelay(delayMs)))
    }

    fun requests(): List<LoggedRequest> = server.findAll(anyRequestedFor(anyUrl()))

    /** O corpo de uma cobrança no formato da API Pix, com [pix] como os itens de pagamento (JSON cru). */
    fun charge(
        txid: String,
        status: String,
        amount: String,
        pix: String? = null,
    ): String =
        """{"txid":"$txid","status":"$status","calendario":{"criacao":"2026-11-21T10:00:00Z","expiracao":3600},""" +
            """"valor":{"original":"$amount"},"chave":"chave-do-hotel","pixCopiaECola":"00020126-copia-e-cola"""" +
            pix?.let { ""","pix":$it""" }.orEmpty() + "}"

    /** Um item de pagamento Pix. */
    fun payment(
        endToEndId: String,
        txid: String,
        amount: String,
        at: String = "2026-11-21T10:05:00.123Z",
    ): String = """{"endToEndId":"$endToEndId","txid":"$txid","valor":"$amount","horario":"$at","infoPagador":"x"}"""

    /** O corpo de uma devolução no formato da API Pix. */
    fun refund(
        refundId: String,
        returnId: String,
        amount: String,
        status: String,
    ): String =
        """{"id":"$refundId","rtrId":"$returnId","valor":"$amount",""" +
            """"horario":{"solicitacao":"2026-11-21T11:00:00Z"},"status":"$status"}"""

    private fun json(
        status: Int,
        body: String,
    ) = aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)

    private const val SETTLE_MS = 100L
    private const val OK = 200
    private const val CREATED = 201
}
