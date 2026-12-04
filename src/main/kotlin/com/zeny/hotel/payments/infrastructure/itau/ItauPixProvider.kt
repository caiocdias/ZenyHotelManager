package com.zeny.hotel.payments.infrastructure.itau

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PixChargeProvider
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRefundStatus
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.RefundProvider
import com.zeny.hotel.payments.application.TransactionSource
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.wire.CallRecorder
import com.zeny.hotel.payments.infrastructure.wire.ChargeBody
import com.zeny.hotel.payments.infrastructure.wire.RefundBody
import com.zeny.hotel.payments.infrastructure.wire.Reply
import com.zeny.hotel.payments.infrastructure.wire.TransactionPage
import com.zeny.hotel.payments.infrastructure.wire.chargeOf
import com.zeny.hotel.payments.infrastructure.wire.failureOf
import com.zeny.hotel.payments.infrastructure.wire.jsonBytes
import com.zeny.hotel.payments.infrastructure.wire.pixAmount
import com.zeny.hotel.payments.infrastructure.wire.pixPageOf
import com.zeny.hotel.payments.infrastructure.wire.readTree
import com.zeny.hotel.payments.infrastructure.wire.refundOf
import com.zeny.hotel.payments.infrastructure.wire.requestUri
import com.zeny.hotel.payments.infrastructure.wire.text
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.ssl.NoSuchSslBundleException
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.SslBundles
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder
import java.time.Clock
import java.time.Instant

/**
 * O PSP Pix do Itaú (`ITAU`, D1 e E09 do M7): a API Pix padrão do BCB (`PUT`/`GET /cob/{txid}`,
 * `PUT`/`GET /pix/{e2eid}/devolucao/{id}` e `GET /pix` paginado, o mesmo fio do `FAKE_PSP` em `infrastructure/wire`),
 * com token OAuth2 por `client_credentials` e mTLS com o certificado de cliente do SSL bundle `zeny.payments.itau`
 * em toda chamada, inclusive a do token ([ItauProperties]).
 *
 * - **Sem webhook** ([acceptsWebhook] falso, decisão do usuário na E09): o Itaú chama o callback com mTLS, que a cadeia
 *   do webhook não verifica; a confirmação vem só da consulta pelo job `payments-pix-checks`.
 * - **Prazo:** o token e a chamada à API cabem juntos em `connect-timeout + read-timeout` ([ItauHttp]); o token fica em
 *   cache ([ItauTokens]) e cai no `401`.
 * - **`404`:** só é `NOT_FOUND` com o `type` do BCB do recurso (`CobNaoEncontrado`, `PixDevolucaoNaoEncontrada`),
 *   lido sem ir a log; outro `404` (rota, gateway) é `SERVER_ERROR`, para nunca liberar reenvio nem vencimento sem
 *   prova. Nenhum outro texto de erro é interpretado nem registrado.
 * - O mais o padrão de [com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider]: leitura da conexão a cada
 *   chamada, uma linha do [PaymentIntegrationLog] por chamada HTTP (o token é a operação `token`), falha só com a
 *   [ProviderFailure], resposta ambígua, incompleta ou acima de 1 MiB como `UNKNOWN_OUTCOME`.
 *
 * O contrato segue o `openapi.yaml` do BCB (`bacen/pix-api` 2.11.0-rc1) e o que é público do Itaú; o portal do Itaú
 * não pôde ser lido na E09, e a E36 confere com as credenciais de sandbox: escopos, cabeçalhos próprios
 * (`x-itau-apikey`, `x-itau-correlationID`), as URLs da sandbox, o formato dos erros e o expurgo de cobranças.
 */
@Component
@Suppress("TooManyFunctions", "LongParameterList") // uma função por operação da porta; os colaboradores do adaptador
class ItauPixProvider(
    private val connections: PaymentProviderConnectionSource,
    private val integrationLog: PaymentIntegrationLog,
    private val sslBundles: SslBundles,
    private val itau: ItauProperties = ItauProperties(),
    private val properties: PaymentsProperties = PaymentsProperties(),
    clock: Clock = Clock.systemUTC(),
) : PixChargeProvider,
    RefundProvider,
    TransactionSource,
    IntegratedPaymentProvider {
    override val code = CODE

    override val allowsProduction = true

    override val acceptsWebhook = false

    private val http = ItauHttp()
    private val tokens = ItauTokens(clock, itau.tokenRefreshMargin)

    init {
        val production = properties.provider(CODE)?.productionUrl
        require(production == null || production.scheme.equals("https", ignoreCase = true)) {
            "zeny.payments.providers.itau.production-url precisa ser https"
        }
    }

    override fun createCharge(charge: NewPixCharge): PixChargeStatus =
        call(
            operation = "createCharge",
            correlationRef = charge.correlationRef,
            method = PUT,
            segments = listOf("cob", charge.txid),
            body =
                jsonBytes(
                    ChargeBody(
                        ChargeBody.Calendar(charge.expiresIn.seconds),
                        ChargeBody.Value(pixAmount(charge.amount)),
                    ),
                ),
            knownRemoteRef = charge.txid,
        ) { tree -> chargeOf(tree, charge.txid)?.takeIf { it.amount == charge.amount } }

    override fun charge(
        txid: String,
        correlationRef: String,
    ): PixChargeStatus =
        call(
            operation = "charge",
            correlationRef = correlationRef,
            method = GET,
            segments = listOf("cob", txid),
            knownRemoteRef = txid,
            notFoundType = "CobNaoEncontrado",
        ) { tree -> chargeOf(tree, txid) }

    override fun refund(refund: NewProviderRefund): ProviderRefundStatus =
        call(
            operation = "refund",
            correlationRef = refund.correlationRef,
            method = PUT,
            segments = listOf("pix", refund.endToEndId, "devolucao", refund.refundId),
            body = jsonBytes(RefundBody(pixAmount(refund.amount))),
            knownRemoteRef = refund.refundId,
            remoteRefOf = { it.returnId },
        ) { tree -> refundOf(tree, refund.refundId)?.takeIf { it.amount == refund.amount } }

    override fun refundStatus(
        endToEndId: String,
        refundId: String,
        correlationRef: String,
    ): ProviderRefundStatus =
        call(
            operation = "refundStatus",
            correlationRef = correlationRef,
            method = GET,
            segments = listOf("pix", endToEndId, "devolucao", refundId),
            knownRemoteRef = refundId,
            remoteRefOf = { it.returnId },
            notFoundType = "PixDevolucaoNaoEncontrada",
        ) { tree -> refundOf(tree, refundId) }

    /**
     * Os Pix recebidos no período (`GET /pix?inicio=&fim=`), página a página ([PAGE_SIZE] por página, no máximo
     * [MAX_PAGES], dentro de `zeny.payments.reconciliation.read-deadline` somando as páginas). Uma página fora do
     * formato, páginas demais ou o prazo estourado derrubam a leitura inteira: nunca há resultado parcial.
     */
    override fun transactions(
        from: Instant,
        to: Instant,
        correlationRef: String,
    ): List<ProviderTransaction> {
        val started = System.nanoTime()
        val deadline = properties.reconciliation.readDeadline.toNanos()
        val result = mutableListOf<ProviderTransaction>()
        var index = 0
        var pages: Int
        do {
            val page = transactionPage(from, to, index, correlationRef)
            pages = page.pages
            if (pages > MAX_PAGES) throw readFailure(ProviderFailure.UNKNOWN_OUTCOME, "acima de $MAX_PAGES páginas")
            if (System.nanoTime() - started > deadline) throw readFailure(ProviderFailure.UNAVAILABLE, "prazo total")
            result += page.items
            index++
        } while (index < pages)
        return result
    }

    private fun transactionPage(
        from: Instant,
        to: Instant,
        index: Int,
        correlationRef: String,
    ): TransactionPage =
        call(
            operation = "transactions",
            correlationRef = correlationRef,
            method = GET,
            segments = listOf("pix"),
            query =
                mapOf(
                    "inicio" to from.toString(),
                    "fim" to to.toString(),
                    "paginacao.paginaAtual" to index.toString(),
                    "paginacao.itensPorPagina" to PAGE_SIZE.toString(),
                ),
            knownRemoteRef = correlationRef,
        ) { tree -> pixPageOf(tree, index) }

    private fun readFailure(
        failure: ProviderFailure,
        reason: String,
    ): PaymentProviderException {
        log.warn("Pagamentos {} transactions: leitura abandonada ({})", code, reason)
        return PaymentProviderException(failure, null, "transactions")
    }

    /**
     * Faz uma chamada à API: lê a conexão, a URL do token e o bundle (sem algum deles, `NOT_CONFIGURED` sem chamar
     * nada), obtém o token e envia, tudo dentro do mesmo prazo. Só um `2xx` chega ao [parse] (`null` ou exceção é
     * resposta ambígua); [remoteRefOf] ou [knownRemoteRef] dão a referência que vai ao registro.
     */
    @Suppress("LongParameterList", "ThrowsCount")
    private fun <T : Any> call(
        operation: String,
        correlationRef: String,
        method: String,
        segments: List<String>,
        body: ByteArray? = null,
        query: Map<String, String> = emptyMap(),
        knownRemoteRef: String,
        remoteRefOf: (T) -> String? = { null },
        notFoundType: String? = null,
        parse: (JsonNode?) -> T?,
    ): T {
        val target = target(operation)
        val budget = target.connection.connectTimeout.plus(target.connection.readTimeout)
        val deadline = System.nanoTime() + budget.toNanos()
        val token = token(target, operation, correlationRef, deadline)
        val recorder = CallRecorder(log, integrationLog, code, target.connection, operation, correlationRef)

        fun fail(
            failure: ProviderFailure,
            status: Int?,
        ): Nothing {
            recorder.record(failure.name, status, knownRemoteRef)
            throw PaymentProviderException(failure, status, operation)
        }

        val uri =
            try {
                requestUri(target.connection.baseUrl, segments, query)
            } catch (e: IllegalArgumentException) {
                log.warn("Pagamentos {} {}: montagem da URL falhou ({})", code, operation, e.javaClass.simpleName)
                fail(ProviderFailure.INTERNAL_ERROR, null)
            }
        val headers =
            buildMap {
                put("Authorization", "Bearer $token")
                put("Accept", JSON)
                if (body != null) put("Content-Type", JSON)
            }
        val request = ItauHttp.Outgoing(method, uri, headers, body)
        val reply = send(target, request, deadline, operation, write = method != GET) { fail(it, null) }
        when {
            reply.status == HTTP_UNAUTHORIZED -> {
                tokens.evict(target.tokenKey)
                fail(ProviderFailure.UNAUTHORIZED, reply.status)
            }

            reply.status == HTTP_NOT_FOUND -> {
                val proven = proves(reply, notFoundType)
                fail(if (proven) ProviderFailure.NOT_FOUND else ProviderFailure.SERVER_ERROR, reply.status)
            }

            reply.status !in HTTP_OK_RANGE -> {
                fail(failureOf(reply.status), reply.status)
            }

            !reply.complete -> {
                fail(ProviderFailure.UNKNOWN_OUTCOME, reply.status)
            }
        }
        val result =
            try {
                parse(readTree(reply.body))
            } catch (_: RuntimeException) {
                null
            } ?: fail(ProviderFailure.UNKNOWN_OUTCOME, reply.status)
        recorder.record(CallRecorder.SUCCESS, reply.status, remoteRefOf(result) ?: knownRemoteRef)
        return result
    }

    /** O token válido do cache, ou um novo pedido ao Itaú (registrado como a operação `token`). */
    @Suppress("ThrowsCount")
    private fun token(
        target: Target,
        operation: String,
        correlationRef: String,
        deadline: Long,
    ): String {
        tokens.valid(target.tokenKey)?.let { return it }
        val recorder = CallRecorder(log, integrationLog, code, target.connection, TOKEN_OPERATION, correlationRef)

        fun fail(
            failure: ProviderFailure,
            status: Int?,
        ): Nothing {
            recorder.record(failure.name, status, null)
            throw PaymentProviderException(failure, status, operation)
        }

        val form =
            "grant_type=client_credentials&client_id=${encode(target.connection.clientId)}" +
                "&client_secret=${encode(target.connection.clientSecret)}"
        val request =
            ItauHttp.Outgoing(
                "POST",
                target.tokenUrl,
                mapOf("Content-Type" to FORM, "Accept" to JSON),
                form.toByteArray(Charsets.UTF_8),
            )
        // O token não grava nada no Itaú: nenhuma falha dele é resultado incerto.
        val reply = send(target, request, deadline, TOKEN_OPERATION, write = false) { fail(it, null) }
        when (reply.status) {
            HTTP_BAD_REQUEST, HTTP_UNAUTHORIZED -> fail(ProviderFailure.UNAUTHORIZED, reply.status)
            HTTP_FORBIDDEN -> fail(ProviderFailure.FORBIDDEN, reply.status)
            !in HTTP_OK_RANGE -> fail(ProviderFailure.SERVER_ERROR, reply.status)
        }
        val token =
            reply.body
                .takeIf { reply.complete }
                ?.let(::readTree)
                ?.let { tokens.store(target.tokenKey, it) }
                ?: fail(ProviderFailure.SERVER_ERROR, reply.status)
        recorder.record(CallRecorder.SUCCESS, reply.status, null)
        return token
    }

    /** Envia; uma falha de transporte vira [onFailure] com a classificação de [ItauHttp.transportFailure]. */
    @Suppress("TooGenericExceptionCaught")
    private fun send(
        target: Target,
        request: ItauHttp.Outgoing,
        deadline: Long,
        operation: String,
        write: Boolean,
        onFailure: (ProviderFailure) -> Nothing,
    ): Reply =
        try {
            http.send(target.bundle, target.connection.connectTimeout, request, deadline)
        } catch (e: Exception) {
            // Só a classe: a mensagem e a causa do cliente HTTP podem trazer a URL ou o corpo.
            log.warn("Pagamentos {} {}: falha no envio ({})", code, operation, e.javaClass.simpleName)
            onFailure(ItauHttp.transportFailure(e, write))
        }

    /** O `404` prova a ausência só com o `type` do BCB do recurso; o corpo nunca vai a log. */
    private fun proves(
        reply: Reply,
        notFoundType: String?,
    ): Boolean =
        notFoundType != null &&
            reply.complete &&
            readTree(reply.body)?.text("type")?.endsWith("/error/$notFoundType") == true

    /** Para onde e com o quê chamar: sem conexão, URL do token ou bundle, `NOT_CONFIGURED` sem chamar nada. */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    private fun target(operation: String): Target {
        val connection =
            try {
                connections.current(code)
            } catch (e: RuntimeException) {
                log.warn("Pagamentos {} {}: leitura da conexão falhou ({})", code, operation, e.javaClass.simpleName)
                throw PaymentProviderException(ProviderFailure.INTERNAL_ERROR, null, operation)
            } ?: throw PaymentProviderException(ProviderFailure.NOT_CONFIGURED, null, operation)
        val tokenUrl =
            itau.tokenUrl(connection.environment) ?: run {
                log.warn("Pagamentos {} {}: sem URL do token em {}", code, operation, connection.environment)
                throw PaymentProviderException(ProviderFailure.NOT_CONFIGURED, null, operation)
            }
        val bundle =
            try {
                sslBundles.getBundle(itau.sslBundle)
            } catch (_: NoSuchSslBundleException) {
                log.warn("Pagamentos {} {}: sem o SSL bundle do certificado de cliente", code, operation)
                throw PaymentProviderException(ProviderFailure.NOT_CONFIGURED, null, operation)
            }
        return Target(connection, tokenUrl, bundle, ItauTokens.Key.of(connection, tokenUrl))
    }

    private class Target(
        val connection: PaymentProviderConnection,
        val tokenUrl: URI,
        val bundle: SslBundle,
        val tokenKey: ItauTokens.Key,
    ) {
        override fun toString(): String = "Target(environment=${connection.environment})"
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    companion object {
        val CODE = PaymentProviderCode("ITAU")
        private val log: Logger = LoggerFactory.getLogger(ItauPixProvider::class.java)
        private const val TOKEN_OPERATION = "token"
        private const val GET = "GET"
        private const val PUT = "PUT"
        private const val JSON = "application/json"
        private const val FORM = "application/x-www-form-urlencoded"
        private val HTTP_OK_RANGE = 200..299
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404

        /** As páginas dos Pix recebidos: o tamanho e o máximo (como no `FAKE_PSP`, D2 da E05 do M7). */
        const val PAGE_SIZE = 100
        const val MAX_PAGES = 50
    }
}
