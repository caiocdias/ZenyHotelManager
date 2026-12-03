// Uma função por campo lido ou por regra da classificação, como no par SerproFnrhWire/SerproFnrhSupport da FNRH; o
// plano fixa um arquivo só para o protocolo do falso.
@file:Suppress("TooManyFunctions")

package com.zeny.hotel.payments.infrastructure.fake

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.NewTerminalOperation
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.PixPayment
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderIds
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.application.ProviderRefundStatus
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalOperationCapture
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.Money
import org.slf4j.Logger
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriUtils
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.time.Instant
import java.util.Base64

// O protocolo mínimo do FAKE_PSP (D9 da E01 do M7), inspirado na API Pix do BCB
// (docs/payments/provider-port-matrix.md): os corpos, a leitura das respostas, a classificação das falhas (D5) e o
// registro de cada chamada. Nada daqui é a API da porta. Nenhum cuidado em volta da chamada troca o resultado do
// provedor nem leva mensagem, causa, URL, corpo ou credencial ao log.

private val wireMapper: JsonMapper = JsonMapper.builder().build()

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CLIENT_ERROR = 400
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_CLIENT_ERROR_END = 499
private const val CAUSE_DEPTH = 10
private const val MAX_BODY_BYTES = 1 shl 20
private const val NANOS_PER_MILLI = 1_000_000L

/** O valor da API Pix: até 10 dígitos, ponto e 2 casas (`150.00`). */
private val PIX_AMOUNT = Regex("^[0-9]{1,10}\\.[0-9]{2}$")

/** A nossa referência de correlação, como vai ao log; outra forma vira `?` (nunca uma quebra de linha no log). */
private val LOGGABLE_REF = Regex("^[A-Za-z0-9._-]{1,100}$")

/** O status e o corpo da resposta, até 1 MiB; [complete] é falso se o corpo passava disso (e foi cortado). */
internal class Reply(
    val status: Int,
    val body: ByteArray,
    val complete: Boolean,
)

// ---- os corpos

/** `PUT /cob/{txid}`: a validade em segundos e o valor original. Sem devedor: nenhum dado pessoal sai. */
internal class ChargeBody(
    @get:JsonProperty("calendario") val calendar: Calendar,
    @get:JsonProperty("valor") val value: Value,
) {
    class Calendar(
        @get:JsonProperty("expiracao") val expiresInSeconds: Long,
    )

    class Value(
        @get:JsonProperty("original") val original: String,
    )
}

/** `PUT /pix/{e2eid}/devolucao/{id}`: o valor a devolver. */
internal class RefundBody(
    @get:JsonProperty("valor") val value: String,
)

/**
 * `POST /v1/orders`: o terminal, a referência e o valor em texto (`"50.00"`) e, só na pré-autorização, o
 * `capture_mode: "manual"` (a venda não manda o campo). Nenhum dado de cartão ou pessoal.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
internal class OrderBody(
    @get:JsonProperty("type") val type: String,
    @get:JsonProperty("external_reference") val externalReference: String,
    @get:JsonProperty("transactions") val transactions: Transactions,
    @get:JsonProperty("config") val config: Config,
    @get:JsonProperty("capture_mode") val captureMode: String?,
) {
    class Transactions(
        @get:JsonProperty("payments") val payments: List<Payment>,
    )

    class Payment(
        @get:JsonProperty("amount") val amount: String,
    )

    class Config(
        @get:JsonProperty("point") val point: Point,
    )

    class Point(
        @get:JsonProperty("terminal_id") val terminalId: String,
    )

    companion object {
        fun of(op: NewTerminalOperation) =
            OrderBody(
                type = "point",
                externalReference = op.operationId,
                transactions = Transactions(listOf(Payment(pixAmount(op.amount)))),
                config = Config(Point(op.terminalRef)),
                captureMode = "manual".takeIf { op.capture == TerminalCaptureMode.MANUAL },
            )
    }
}

/** `POST /v1/orders/{id}/capture`: o valor capturado da pré-autorização, em texto (`"300.00"`). */
internal class CaptureBody(
    @get:JsonProperty("transactions") val transactions: OrderBody.Transactions,
) {
    companion object {
        fun of(capture: TerminalOperationCapture): CaptureBody =
            CaptureBody(OrderBody.Transactions(listOf(OrderBody.Payment(pixAmount(capture.amount)))))
    }
}

internal fun jsonBytes(body: Any): ByteArray = wireMapper.writeValueAsBytes(body)

/** O valor no formato da API Pix (duas casas, ponto). */
internal fun pixAmount(amount: Money): String = amount.amount.toPlainString()

// ---- a leitura das respostas: `null` (ou exceção) é resposta ambígua ou incompleta, e o adaptador falha fechado

/** O JSON da resposta, ou `null` se o corpo está vazio ou não é JSON. */
internal fun readTree(bytes: ByteArray): JsonNode? =
    if (bytes.isEmpty()) {
        null
    } else {
        try {
            wireMapper.readTree(bytes)
        } catch (_: JacksonException) {
            null
        }
    }

internal fun JsonNode.text(field: String): String? =
    get(field)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }

internal fun money(text: String?): Money? = text?.takeIf(PIX_AMOUNT::matches)?.let { Money.of(BigDecimal(it)) }

/**
 * A cobrança da resposta: o `txid` tem de ser o pedido, a situação uma das quatro da API Pix e o valor presente. Paga
 * (`CONCLUIDA`), traz exatamente um item em `pix`, do mesmo `txid`; fora disso, nenhum.
 */
@Suppress("ReturnCount") // cada campo ausente ou ambíguo é uma saída
internal fun chargeOf(
    tree: JsonNode?,
    expectedTxid: String,
): PixChargeStatus? {
    if (tree == null || tree.text("txid") != expectedTxid) return null
    val state = chargeStateOf(tree.text("status")) ?: return null
    val amount = money(tree.get("valor")?.text("original")) ?: return null
    val items = tree.get("pix")?.takeUnless { it.isNull }
    if (items != null && !items.isArray) return null
    val payments = items?.values()?.toList().orEmpty()
    val payment =
        when {
            state != PixChargeState.COMPLETED && payments.isEmpty() -> null
            state == PixChargeState.COMPLETED && payments.size == 1 -> paymentOf(payments.single(), expectedTxid)
            else -> return null
        }
    if (state == PixChargeState.COMPLETED && payment == null) return null
    return PixChargeStatus(expectedTxid, state, amount, tree.text("pixCopiaECola"), payment)
}

private fun chargeStateOf(status: String?): PixChargeState? =
    when (status) {
        "ATIVA" -> PixChargeState.ACTIVE
        "CONCLUIDA" -> PixChargeState.COMPLETED
        "REMOVIDA_PELO_USUARIO_RECEBEDOR" -> PixChargeState.REMOVED_BY_RECEIVER
        "REMOVIDA_PELO_PSP" -> PixChargeState.REMOVED_BY_PROVIDER
        else -> null
    }

/** O pagamento de uma cobrança paga: o `endToEndId` (conferido pelo [PixPayment]), o `txid`, o valor e o horário. */
private fun paymentOf(
    item: JsonNode,
    expectedTxid: String,
): PixPayment? {
    if (item.text("txid") != expectedTxid) return null
    val endToEndId = item.text("endToEndId")
    val amount = money(item.text("valor"))
    val paidAt = item.text("horario")?.let(Instant::parse)
    return if (endToEndId != null && amount != null && paidAt != null) PixPayment(endToEndId, amount, paidAt) else null
}

/** A devolução da resposta: o `id` tem de ser o pedido, com `rtrId`, valor e uma das três situações da API Pix. */
internal fun refundOf(
    tree: JsonNode?,
    expectedRefundId: String,
): ProviderRefundStatus? {
    if (tree == null || tree.text("id") != expectedRefundId) return null
    val returnId = tree.text("rtrId")
    val amount = money(tree.text("valor"))
    val state =
        when (tree.text("status")) {
            "EM_PROCESSAMENTO" -> ProviderRefundState.PROCESSING
            "DEVOLVIDO" -> ProviderRefundState.REFUNDED
            "NAO_REALIZADO" -> ProviderRefundState.NOT_DONE
            else -> null
        }
    return if (returnId != null && amount != null && state != null) {
        ProviderRefundStatus(expectedRefundId, returnId, state, amount)
    } else {
        null
    }
}

// ---- as transações do período (E05): uma página por chamada; página fora do formato falha a leitura inteira

/** Uma página de transações lidas e o total de páginas que o provedor diz ter. */
internal class TransactionPage(
    val items: List<ProviderTransaction>,
    val pages: Int,
)

/** Um inteiro não negativo do JSON (`null` se ausente, não inteiro ou negativo). */
internal fun JsonNode.count(field: String): Int? = get(field)?.takeIf { it.isInt }?.intValue()?.takeIf { it >= 0 }

/**
 * A página [expectedPage] (a partir de 0) da consulta de Pix recebidos (`GET /pix?inicio=&fim=`, paginada por
 * `parametros.paginacao`): a página e o total de páginas, e cada item com `endToEndId` no padrão estrito, valor
 * positivo e horário; o `txid` falta ou é o do padrão do BCB (Pix direto na chave não tem `txid`). Qualquer item fora
 * disso derruba a página (`null`).
 */
@Suppress("ReturnCount", "ComplexCondition") // cada campo fora do formato derruba a página
internal fun pixPageOf(
    tree: JsonNode?,
    expectedPage: Int,
): TransactionPage? {
    val paging = tree?.get("parametros")?.get("paginacao")
    val pages = paging?.count("quantidadeDePaginas")
    val items = tree?.get("pix")?.takeIf { it.isArray }
    if (paging == null || items == null || pages == null || paging.count("paginaAtual") != expectedPage) return null
    val transactions = items.values().map { pixTransactionOf(it) ?: return null }
    return TransactionPage(transactions, pages)
}

private fun pixTransactionOf(item: JsonNode): ProviderTransaction? {
    val endToEndId = item.text("endToEndId")?.takeIf(PaymentIdentifiers::isEndToEndId)
    val amount = money(item.text("valor"))
    val at = item.text("horario")?.let(Instant::parse)
    if (endToEndId == null || amount == null || at == null) return null
    return ProviderTransaction(
        kind = ProviderTransactionKind.PIX,
        reference = endToEndId,
        amount = amount,
        occurredAt = at,
        ourReference = item.text("txid")?.takeIf(ProviderIds::isTxid),
    )
}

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

/** `Authorization: Bearer` com `clientId:clientSecret` em Base64 URL-safe, sem preenchimento (sem fluxo OAuth, D9). */
internal fun bearer(connection: PaymentProviderConnection): String =
    "Bearer " +
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString("${connection.clientId}:${connection.clientSecret}".toByteArray(Charsets.UTF_8))

/** Envia a requisição e lê o status e o corpo (até 1 MiB, marcando se passava disso); nunca lança por status HTTP. */
internal fun RestClient.sendRequest(
    connection: PaymentProviderConnection,
    method: HttpMethod,
    uri: URI,
    body: ByteArray?,
    extraHeaders: Map<String, String> = emptyMap(),
): Reply =
    method(method)
        .uri(uri)
        .headers { h ->
            h.set("Authorization", bearer(connection))
            h.set("Accept", MediaType.APPLICATION_JSON_VALUE)
            extraHeaders.forEach { (name, value) -> h.set(name, value) }
            if (body != null) h.set("Content-Type", MediaType.APPLICATION_JSON_VALUE)
        }.apply { body?.let { body(it) } }
        .exchange { _, response ->
            // Lê um byte além do limite para saber se o corpo acabou.
            val bytes = response.body.readNBytes(MAX_BODY_BYTES + 1)
            Reply(
                response.statusCode.value(),
                bytes.copyOf(minOf(bytes.size, MAX_BODY_BYTES)),
                bytes.size <= MAX_BODY_BYTES,
            )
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
