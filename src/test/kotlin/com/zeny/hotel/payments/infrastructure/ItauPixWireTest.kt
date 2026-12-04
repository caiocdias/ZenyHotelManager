package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.MappingBuilder
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.itau.ItauPixProvider
import com.zeny.hotel.payments.infrastructure.itau.ItauProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.ssl.DefaultSslBundleRegistry
import org.springframework.boot.ssl.SslBundle
import java.math.BigDecimal
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * O adaptador `ITAU` (E09 do M7) contra o Itaú de mentira em HTTPS com mTLS ([ItauTestServer]), sem Spring: o token
 * OAuth2 por `client_credentials` e o cache dele, a API Pix do BCB (`PUT`/`GET /cob/{txid}`,
 * `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, `GET /pix` paginado), a classificação de cada falha, a prova do `404`, o
 * prazo da chamada inteira e o registro de cada chamada, inclusive a do token. O contrato segue o `openapi.yaml` do BCB
 * (`bacen/pix-api` 2.11.0-rc1) e o que é público do Itaú; a E36 confere com as credenciais de sandbox.
 */
class ItauPixWireTest {
    private val server = ItauTestServer.server
    private val calls = mutableListOf<PaymentIntegrationCall>()
    private val clock = MutableClock(Instant.parse("2026-12-04T15:00:00Z"))
    private var connection: PaymentProviderConnection? = connection()
    private val bundles = DefaultSslBundleRegistry().apply { registerBundle(BUNDLE, ItauTestServer.clientBundle) }

    private val log =
        object : PaymentIntegrationLog {
            override fun record(call: PaymentIntegrationCall) {
                calls += call
            }

            override fun lastSuccessAt(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): Instant? = null

            override fun lastFailure(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): PaymentProviderLastFailure? = null
        }

    private val itau = ItauProperties(sslBundle = BUNDLE, homologationTokenUrl = URI.create(ItauTestServer.tokenUrl))

    private val provider = ItauPixProvider({ connection }, log, bundles, itau, clock = clock)

    private val txid = PaymentIdentifiers.newServerReference()
    private val refundId = PaymentIdentifiers.newServerReference()
    private val amount = Money.of(BigDecimal("150.00"))

    @BeforeEach
    fun setUp() {
        server.resetAll()
        stubToken("tok-1")
    }

    @Test
    fun `the adapter is ITAU, allowed in production and without webhook`() {
        provider.code shouldBe PaymentProviderCode("ITAU")
        provider.allowsProduction shouldBe true
        provider.acceptsWebhook shouldBe false
    }

    @Test
    fun `a charge is created over mTLS with a client_credentials token, and both calls are recorded`() {
        server.stubFor(
            put(urlEqualTo("$API/cob/$txid"))
                .withBearer("tok-1")
                .withRequestBody(equalToJson("""{"calendario":{"expiracao":3600},"valor":{"original":"150.00"}}"""))
                .willReturn(json(CREATED, charge("ATIVA"))),
        )

        val created = provider.createCharge(NewPixCharge(txid, amount, Duration.ofHours(1), CORRELATION))

        created.txid shouldBe txid
        created.state shouldBe PixChargeState.ACTIVE
        created.amount shouldBe amount
        created.copyAndPaste shouldBe COPY
        server.verify(
            1,
            postRequestedFor(urlEqualTo(TOKEN))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
                .withRequestBody(containing("grant_type=client_credentials"))
                .withRequestBody(containing("client_id=${ItauTestServer.CLIENT_ID}"))
                .withRequestBody(containing("client_secret=${ItauTestServer.CLIENT_SECRET}")),
        )
        calls.map { it.operation to it.outcome } shouldContainExactly
            listOf("token" to "SUCCESS", "createCharge" to "SUCCESS")
        calls.first().remoteRef shouldBe null
        calls.last().remoteRef shouldBe txid
        calls.forEach { it.provider shouldBe PaymentProviderCode("ITAU") }
    }

    @Test
    fun `the token is reused until near its expiry and then renewed`() {
        stubChargeGet(OK, charge("ATIVA"))

        repeat(2) { provider.charge(txid, CORRELATION) }
        server.verify(1, postRequestedFor(urlEqualTo(TOKEN)))

        clock.advance(Duration.ofSeconds(TOKEN_LIFETIME_S - 30))
        provider.charge(txid, CORRELATION)

        server.verify(2, postRequestedFor(urlEqualTo(TOKEN)))
    }

    @Test
    fun `a 401 from the API is UNAUTHORIZED and drops the cached token`() {
        stubChargeGet(UNAUTHORIZED, "")

        shouldFail(ProviderFailure.UNAUTHORIZED) { provider.charge(txid, CORRELATION) }

        stubToken("tok-2")
        server.stubFor(get(urlEqualTo("$API/cob/$txid")).withBearer("tok-2").willReturn(json(OK, charge("ATIVA"))))
        provider.charge(txid, CORRELATION).state shouldBe PixChargeState.ACTIVE
        server.verify(2, postRequestedFor(urlEqualTo(TOKEN)))
    }

    @Test
    fun `a refused or broken token never reaches the API, and is not an unknown outcome`() {
        val cases =
            listOf(
                aResponse().withStatus(UNAUTHORIZED) to ProviderFailure.UNAUTHORIZED,
                aResponse().withStatus(BAD_REQUEST) to ProviderFailure.UNAUTHORIZED,
                aResponse().withStatus(FORBIDDEN) to ProviderFailure.FORBIDDEN,
                aResponse().withStatus(SERVICE_UNAVAILABLE) to ProviderFailure.SERVER_ERROR,
                json(OK, """{"token_type":"Bearer","expires_in":300}""") to ProviderFailure.SERVER_ERROR,
                json(OK, """{"access_token":"t","token_type":"Bearer","expires_in":0}""") to
                    ProviderFailure.SERVER_ERROR,
                json(OK, """{"access_token":"t","token_type":"MAC","expires_in":300}""") to
                    ProviderFailure.SERVER_ERROR,
                json(OK, "<html/>") to ProviderFailure.SERVER_ERROR,
            )
        for ((response, failure) in cases) {
            withClue(failure to response.build().status) {
                server.resetAll()
                server.stubFor(post(urlEqualTo(TOKEN)).willReturn(response))
                calls.clear()

                shouldFail(failure) {
                    provider.createCharge(NewPixCharge(txid, amount, Duration.ofHours(1), CORRELATION))
                }

                server.verify(0, putRequestedFor(urlPathEqualTo("$API/cob/$txid")))
                calls.map { it.operation } shouldContainExactly listOf("token")
            }
        }
    }

    @Test
    fun `a paid charge carries the single payment, with the BCB time in any offset`() {
        stubChargeGet(OK, charge("CONCLUIDA", paidAt = "2026-12-04T12:01:30.358-03:00"))

        val paid = provider.charge(txid, CORRELATION)

        paid.state shouldBe PixChargeState.COMPLETED
        val payment = paid.payment.shouldNotBeNull()
        payment.endToEndId shouldBe END_TO_END
        payment.amount shouldBe amount
        payment.paidAt shouldBe Instant.parse("2026-12-04T15:01:30.358Z")
    }

    @Test
    fun `a 404 is NOT_FOUND only with the BCB not-found type of the resource`() {
        stubChargeGet(NOT_FOUND, problem("CobNaoEncontrado"))
        shouldFail(ProviderFailure.NOT_FOUND) { provider.charge(txid, CORRELATION) }

        for (body in listOf("", problem("NaoEncontrado"), problem("PixDevolucaoNaoEncontrada"), "<html/>")) {
            withClue(body) {
                stubChargeGet(NOT_FOUND, body)
                shouldFail(ProviderFailure.SERVER_ERROR) { provider.charge(txid, CORRELATION) }
            }
        }

        server.stubFor(
            get(urlEqualTo("$API/pix/$END_TO_END/devolucao/$refundId"))
                .willReturn(json(NOT_FOUND, problem("PixDevolucaoNaoEncontrada"), PROBLEM_JSON)),
        )
        shouldFail(ProviderFailure.NOT_FOUND) { provider.refundStatus(END_TO_END, refundId, CORRELATION) }
    }

    @Test
    fun `a refund is requested and read with the BCB body`() {
        server.stubFor(
            put(urlEqualTo("$API/pix/$END_TO_END/devolucao/$refundId"))
                .withBearer("tok-1")
                .withRequestBody(equalToJson("""{"valor":"150.00"}"""))
                .willReturn(json(CREATED, refund("EM_PROCESSAMENTO"))),
        )
        server.stubFor(
            get(urlEqualTo("$API/pix/$END_TO_END/devolucao/$refundId"))
                .withBearer("tok-1")
                .willReturn(json(OK, refund("DEVOLVIDO"))),
        )

        val requested = provider.refund(NewProviderRefund(END_TO_END, refundId, amount, CORRELATION))
        val read = provider.refundStatus(END_TO_END, refundId, CORRELATION)

        requested.state shouldBe ProviderRefundState.PROCESSING
        requested.returnId shouldBe RETURN_ID
        read.state shouldBe ProviderRefundState.REFUNDED
        calls.last().remoteRef shouldBe RETURN_ID
    }

    @Test
    fun `the received pix of a period are read page by page, only from the pix list`() {
        val from = Instant.parse("2026-12-04T03:00:00Z")
        val to = Instant.parse("2026-12-05T03:00:00Z")
        for (page in 0..1) {
            server.stubFor(
                get(urlPathEqualTo("$API/pix"))
                    .withBearer("tok-1")
                    .withQueryParam("inicio", equalTo(from.toString()))
                    .withQueryParam("fim", equalTo(to.toString()))
                    .withQueryParam("paginacao.paginaAtual", equalTo(page.toString()))
                    .withQueryParam("paginacao.itensPorPagina", equalTo("100"))
                    .willReturn(json(OK, pixPage(page, pages = 2))),
            )
        }

        val transactions = provider.transactions(from, to, CORRELATION)

        transactions.map { it.reference } shouldContainExactly listOf(END_TO_END, END_TO_END_2)
        transactions.first().ourReference shouldBe txid
        transactions.last().ourReference shouldBe null
        server.verify(2, getRequestedFor(urlPathEqualTo("$API/pix")))
    }

    @Test
    fun `each provider status maps to a stable failure, and a reply that does not match fails closed`() {
        val cases =
            listOf(
                aResponse().withStatus(BAD_REQUEST) to ProviderFailure.VALIDATION,
                aResponse().withStatus(FORBIDDEN) to ProviderFailure.FORBIDDEN,
                aResponse().withStatus(TOO_MANY_REQUESTS) to ProviderFailure.SERVER_ERROR,
                aResponse().withStatus(SERVICE_UNAVAILABLE) to ProviderFailure.SERVER_ERROR,
                json(OK, charge("ATIVA", txidInBody = PaymentIdentifiers.newServerReference())) to
                    ProviderFailure.UNKNOWN_OUTCOME,
                json(OK, charge("ATIVA", amountInBody = "149.99")) to ProviderFailure.UNKNOWN_OUTCOME,
                json(OK, "x".repeat(MAX_BODY + 1)) to ProviderFailure.UNKNOWN_OUTCOME,
            )
        for ((response, failure) in cases) {
            withClue(failure to response.build().status) {
                server.stubFor(put(urlEqualTo("$API/cob/$txid")).willReturn(response))
                shouldFail(failure) {
                    provider.createCharge(NewPixCharge(txid, amount, Duration.ofHours(1), CORRELATION))
                }
                calls.last().outcome shouldBe failure.name
            }
        }
    }

    @Test
    fun `a write that times out is UNKNOWN_OUTCOME and a read that times out is UNAVAILABLE`() {
        connection = connection(readTimeout = Duration.ofMillis(SHORT_READ_MS))
        server.stubFor(
            put(urlEqualTo("$API/cob/$txid")).willReturn(json(CREATED, charge("ATIVA")).withFixedDelay(SLOW_MS)),
        )
        stubChargeGet(OK, charge("ATIVA"), delayMs = SLOW_MS)

        shouldFail(ProviderFailure.UNKNOWN_OUTCOME) {
            provider.createCharge(NewPixCharge(txid, amount, Duration.ofHours(1), CORRELATION))
        }
        shouldFail(ProviderFailure.UNAVAILABLE) { provider.charge(txid, CORRELATION) }
    }

    @Test
    fun `the token and the call together fit in connect-timeout plus read-timeout`() {
        connection = connection(readTimeout = Duration.ofMillis(SHORT_READ_MS))
        server.resetAll()
        server.stubFor(post(urlEqualTo(TOKEN)).willReturn(tokenResponse("tok-1").withFixedDelay(HALF_BUDGET_MS)))
        stubChargeGet(OK, charge("ATIVA"), delayMs = HALF_BUDGET_MS)
        val budget = Duration.ofSeconds(CONNECT_S).plusMillis(SHORT_READ_MS).toMillis()

        val started = System.nanoTime()
        shouldFail(ProviderFailure.UNAVAILABLE) { provider.charge(txid, CORRELATION) }
        val elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis()

        elapsed shouldBeLessThan budget + MARGIN_MS
    }

    @Test
    fun `without the client certificate the TLS handshake is refused and nothing is read`() {
        val noCertificate =
            DefaultSslBundleRegistry().apply { registerBundle(BUNDLE, ItauTestServer.bundleWithoutClientCertificate) }
        val bare = ItauPixProvider({ connection }, log, noCertificate, itau, clock = clock)

        shouldFail(ProviderFailure.UNAVAILABLE) { bare.charge(txid, CORRELATION) }

        server.findAll(postRequestedFor(urlEqualTo(TOKEN))).size shouldBe 0
    }

    @Test
    fun `without the SSL bundle, the connection or the token URL nothing is called`() {
        val withoutBundle = ItauPixProvider({ connection }, log, DefaultSslBundleRegistry(), itau, clock = clock)
        shouldFail(ProviderFailure.NOT_CONFIGURED) { withoutBundle.charge(txid, CORRELATION) }

        val withoutTokenUrl = ItauPixProvider({ connection }, log, bundles, ItauProperties(sslBundle = BUNDLE))
        shouldFail(ProviderFailure.NOT_CONFIGURED) { withoutTokenUrl.charge(txid, CORRELATION) }

        connection = null
        shouldFail(ProviderFailure.NOT_CONFIGURED) { provider.charge(txid, CORRELATION) }

        server.allServeEvents.size shouldBe 0
        calls.size shouldBe 0
    }

    @Test
    fun `production URLs must be https`() {
        shouldThrow<IllegalArgumentException> {
            ItauProperties(productionTokenUrl = URI.create("http://sts.example/api/oauth/token"))
        }
        shouldThrow<IllegalArgumentException> {
            ItauPixProvider(
                { connection },
                log,
                bundles,
                itau,
                PaymentsProperties(
                    providers =
                        mapOf("itau" to PaymentsProperties.Provider(productionUrl = URI.create("http://api.example"))),
                ),
            )
        }
    }

    private fun shouldFail(
        failure: ProviderFailure,
        call: () -> Any,
    ) {
        shouldThrow<PaymentProviderException> { call() }.failure shouldBe failure
    }

    private fun stubToken(token: String) {
        server.stubFor(post(urlEqualTo(TOKEN)).willReturn(tokenResponse(token)))
    }

    private fun tokenResponse(token: String) =
        json(OK, """{"access_token":"$token","token_type":"Bearer","expires_in":$TOKEN_LIFETIME_S}""")

    private fun stubChargeGet(
        status: Int,
        body: String,
        delayMs: Int = 0,
    ) {
        val type = if (status == NOT_FOUND) PROBLEM_JSON else "application/json"
        server.stubFor(
            get(urlEqualTo("$API/cob/$txid")).willReturn(json(status, body, type).withFixedDelay(delayMs)),
        )
    }

    private fun MappingBuilder.withBearer(token: String): MappingBuilder =
        withHeader("Authorization", equalTo("Bearer $token"))

    private fun json(
        status: Int,
        body: String,
        type: String = "application/json",
    ): ResponseDefinitionBuilder = aResponse().withStatus(status).withHeader("Content-Type", type).withBody(body)

    private fun charge(
        status: String,
        txidInBody: String = txid,
        amountInBody: String = "150.00",
        paidAt: String = "2026-12-04T15:01:30.358Z",
    ): String {
        val pix =
            if (status == "CONCLUIDA") {
                ""","pix":[{"endToEndId":"$END_TO_END","txid":"$txidInBody","valor":"$amountInBody",""" +
                    """"horario":"$paidAt"}]"""
            } else {
                ""
            }
        return """{"calendario":{"criacao":"2026-12-04T15:00:00.000Z","expiracao":3600},"txid":"$txidInBody",""" +
            """"revisao":0,"loc":{"id":7768,"location":"spi-qrcode.bancoitau.com.br/documentos/abc",""" +
            """"tipoCob":"cob"},"location":"spi-qrcode.bancoitau.com.br/documentos/abc","status":"$status",""" +
            """"valor":{"original":"$amountInBody"},"chave":"hotel@example.com","pixCopiaECola":"$COPY"$pix}"""
    }

    private fun refund(status: String): String =
        """{"id":"$refundId","rtrId":"$RETURN_ID","valor":"150.00",""" +
            """"horario":{"solicitacao":"2026-12-04T15:10:00.000Z"},"status":"$status"}"""

    private fun pixPage(
        page: Int,
        pages: Int,
    ): String {
        val item =
            if (page == 0) {
                """{"endToEndId":"$END_TO_END","txid":"$txid","valor":"150.00","horario":"2026-12-04T15:01:30Z"}"""
            } else {
                """{"endToEndId":"$END_TO_END_2","valor":"80.00","horario":"2026-12-04T16:00:00-03:00"}"""
            }
        return """{"parametros":{"inicio":"2026-12-04T03:00:00Z","fim":"2026-12-05T03:00:00Z",""" +
            """"paginacao":{"paginaAtual":$page,"itensPorPagina":100,"quantidadeDePaginas":$pages,""" +
            """"quantidadeTotalDeItens":2}},"pix":[$item]}"""
    }

    private fun problem(type: String): String =
        """{"type":"https://pix.bcb.gov.br/api/v2/error/$type","title":"Não Encontrado","status":404}"""

    private fun connection(readTimeout: Duration = Duration.ofSeconds(10)) =
        PaymentProviderConnection(
            environment = PaymentProviderEnvironment.HOMOLOGATION,
            baseUrl = URI.create(ItauTestServer.baseUrl),
            clientId = ItauTestServer.CLIENT_ID,
            clientSecret = ItauTestServer.CLIENT_SECRET,
            connectTimeout = Duration.ofSeconds(CONNECT_S),
            readTimeout = readTimeout,
        )

    private companion object {
        const val BUNDLE = "itau"
        const val API = ItauTestServer.API_PATH
        const val TOKEN = ItauTestServer.TOKEN_PATH
        const val CORRELATION = "0193f7a2-1111-7000-8000-000000000009"
        const val END_TO_END = "E60701190202612041201abcDEF12345"
        const val END_TO_END_2 = "E60701190202612041900xyzXYZ98765"
        const val RETURN_ID = "D60701190202612041210abcDEF12345"
        const val COPY = "00020101021226870014br.gov.bcb.pix2565spi-qrcode.bancoitau.com.br/abc6304ABCD"
        const val PROBLEM_JSON = "application/problem+json"
        const val TOKEN_LIFETIME_S = 300L
        const val CONNECT_S = 1L
        const val SHORT_READ_MS = 800L
        const val SLOW_MS = 2500
        const val HALF_BUDGET_MS = 1100
        const val MARGIN_MS = 1000L
        const val MAX_BODY = 1 shl 20
        const val OK = 200
        const val CREATED = 201
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val TOO_MANY_REQUESTS = 429
        const val SERVICE_UNAVAILABLE = 503
    }
}
