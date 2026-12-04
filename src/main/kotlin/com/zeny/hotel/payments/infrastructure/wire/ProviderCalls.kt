package com.zeny.hotel.payments.infrastructure.wire

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.ProviderFailure
import org.slf4j.Logger
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.util.UriUtils
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException

// A chamada a um provedor, comum aos adaptadores: a URL, a classificação das falhas (D5 da E01 do M7) e o registro de
// cada chamada. Nenhum cuidado em volta da chamada troca o resultado do provedor nem leva mensagem, causa, URL,
// corpo ou credencial ao log.

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CLIENT_ERROR = 400
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_CLIENT_ERROR_END = 499
private const val CAUSE_DEPTH = 10
private const val NANOS_PER_MILLI = 1_000_000L

/** O maior corpo de resposta lido (1 MiB); acima dele, a resposta é incompleta. */
internal const val MAX_BODY_BYTES = 1 shl 20

/** A nossa referência de correlação, como vai ao log; outra forma vira `?` (nunca uma quebra de linha no log). */
private val LOGGABLE_REF = Regex("^[A-Za-z0-9._-]{1,100}$")

/** O status e o corpo da resposta, até 1 MiB; [complete] é falso se o corpo passava disso (e foi cortado). */
internal class Reply(
    val status: Int,
    val body: ByteArray,
    val complete: Boolean,
)

// ---- a requisição e a classificação das falhas (D5)

/** A URL: [base] mais os [segments] codificados; só `http` e `https`. Nunca vai a log. */
internal fun requestUri(
    base: URI,
    segments: List<String>,
    query: Map<String, String> = emptyMap(),
): URI =
    URI
        .create(
            base.toString().trimEnd('/') + segments.joinToString("") { "/" + encodeSegment(it) } +
                query.entries.joinToString("&", prefix = if (query.isEmpty()) "" else "?") { (key, value) ->
                    UriUtils.encodeQueryParam(key, Charsets.UTF_8) + "=" +
                        UriUtils.encodeQueryParam(value, Charsets.UTF_8)
                },
        ).also {
            require(it.scheme.equals("http", true) || it.scheme.equals("https", true)) { "esquema não suportado" }
        }

/** Codifica um segmento; `.` e `..` viram `%2E`, para um id nunca navegar no caminho. */
private fun encodeSegment(segment: String): String =
    if (segment == "." || segment == "..") {
        segment.replace(".", "%2E")
    } else {
        UriUtils.encodePathSegment(segment, Charsets.UTF_8)
    }

/** O status HTTP de erro na falha da porta. */
internal fun failureOf(status: Int): ProviderFailure =
    when (status) {
        HTTP_UNAUTHORIZED -> ProviderFailure.UNAUTHORIZED
        HTTP_FORBIDDEN -> ProviderFailure.FORBIDDEN
        HTTP_NOT_FOUND -> ProviderFailure.NOT_FOUND
        HTTP_TOO_MANY_REQUESTS -> ProviderFailure.SERVER_ERROR
        in HTTP_CLIENT_ERROR..HTTP_CLIENT_ERROR_END -> ProviderFailure.VALIDATION
        else -> ProviderFailure.SERVER_ERROR
    }

/**
 * A falha de um envio que não completou. Erro de I/O ao conectar: nada saiu (`UNAVAILABLE`). Outro erro de I/O (o
 * timeout de leitura): numa escrita, o provedor pode ter gravado (`UNKNOWN_OUTCOME`); num `GET`, `UNAVAILABLE`. Outra
 * exceção: `INTERNAL_ERROR`.
 */
internal fun sendFailure(
    e: RuntimeException,
    write: Boolean,
): ProviderFailure =
    when {
        e !is ResourceAccessException -> ProviderFailure.INTERNAL_ERROR
        neverSent(e) -> ProviderFailure.UNAVAILABLE
        write -> ProviderFailure.UNKNOWN_OUTCOME
        else -> ProviderFailure.UNAVAILABLE
    }

private fun neverSent(e: Throwable): Boolean =
    generateSequence(e) { it.cause?.takeIf { cause -> cause !== it } }.take(CAUSE_DEPTH).any {
        it is HttpConnectTimeoutException || it is ConnectException || it is UnknownHostException
    }

// ---- o registro de cada chamada

/**
 * Registra uma chamada (a linha de log e o [PaymentIntegrationLog]) com o que ela já sabe. A linha de log é `INFO` no
 * sucesso e `WARN` na falha, texto fixo do servidor: o provedor, a operação, o ambiente, o resultado, o status HTTP, a
 * duração e a referência de correlação validada. Nenhum texto do provedor, URL, corpo nem credencial. Um registro que
 * falha não troca o resultado do provedor: só a classe vai ao log.
 */
internal class CallRecorder(
    private val log: Logger,
    private val integrationLog: PaymentIntegrationLog,
    private val provider: PaymentProviderCode,
    private val connection: PaymentProviderConnection,
    private val operation: String,
    private val correlationRef: String?,
) {
    private val started = System.nanoTime()

    @Suppress("TooGenericExceptionCaught")
    fun record(
        outcome: String,
        status: Int?,
        remoteRef: String?,
    ) {
        val call =
            PaymentIntegrationCall(
                provider = provider,
                operation = operation,
                environment = connection.environment,
                outcome = outcome,
                httpStatus = status,
                durationMs = (System.nanoTime() - started) / NANOS_PER_MILLI,
                correlationRef = correlationRef,
                remoteRef = remoteRef,
            )
        val ref = correlationRef?.let { if (LOGGABLE_REF.matches(it)) it else "?" } ?: "-"
        val line =
            "Pagamentos $provider $operation ${connection.environment} $outcome (HTTP ${status ?: "-"}), " +
                "${call.durationMs} ms, ref $ref"
        if (outcome == SUCCESS) log.info("{}", line) else log.warn("{}", line)
        try {
            integrationLog.record(call)
        } catch (e: RuntimeException) {
            log.warn("Pagamentos {} {}: o registro da chamada falhou ({})", provider, operation, e.javaClass.simpleName)
        }
    }

    companion object {
        const val SUCCESS = "SUCCESS"
    }
}
