package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.PixWebhooks
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.NoCardNumber
import com.zeny.hotel.shared.ServicePrincipal
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpStatus
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Type

private const val TXID_PATTERN = "^[a-zA-Z0-9]{1,35}$"
private const val MAX_ITEMS = 50

/**
 * O webhook Pix dos provedores de pagamento (D5 da E02 do M7), autenticado pelo segredo do webhook (realm
 * `payments-webhook`, `paymentsWebhookToken`), nunca por usuário. O corpo é só um aviso: a confirmação vem da consulta
 * ao provedor, depois da resposta. Tudo sob `/payments/webhooks/` é só do realm.
 */
@ApiV1Controller
@RequestMapping("/payments/webhooks/{code}")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class PixWebhookController(
    private val webhooks: PixWebhooks,
) {
    @PostMapping("/pix")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        operationId = "receivePixWebhook",
        summary = "Receber o aviso de Pix do provedor",
        description =
            "Chamado pelo provedor de pagamento, com o segredo do webhook dele (`paymentsWebhookToken`, gerado em " +
                "`/payment-providers/{code}/settings/webhook-secret`). Só os `txid` do corpo são lidos (o resto é " +
                "ignorado): cada cobrança pendente do provedor com eles é verificada pela consulta ao provedor, " +
                "depois da resposta; nada é confirmado pelo corpo. Item sem `txid`, ou com `txid` fora do padrão de " +
                "cobrança (26 a 35 letras ou dígitos), é ignorado. A resposta é `204` com o corpo válido, exista ou " +
                "não a cobrança. Segredo ausente, errado ou trocado: 401 `UNAUTHENTICATED`. Segredo de outro " +
                "provedor: 403 `ACCESS_DENIED`. Corpo ilegível, mais de 50 itens ou `txid` que não é de 1 a 35 " +
                "letras ou dígitos: 400. Corpo acima de 16 KiB: 413 `PAYLOAD_TOO_LARGE`.",
        responses = [ApiResponse(responseCode = "204", description = "Aviso recebido.")],
    )
    fun receive(
        @Parameter(description = "Código do provedor que avisa.")
        @PathVariable
        @Pattern(regexp = "^[A-Z][A-Z0-9_]{0,29}$")
        code: String,
        @AuthenticationPrincipal principal: ServicePrincipal,
        @Valid @RequestBody request: PixWebhookRequest,
    ) {
        webhooks.receive(principal, PaymentProviderCode(code), request.pix.mapNotNull { it.txid })
    }
}

@Schema(description = "O aviso de Pix recebido, no formato da API Pix do BCB. Só o `txid` de cada item é lido.")
data class PixWebhookRequest(
    @field:Size(max = MAX_ITEMS)
    @field:Schema(description = "Os Pix recebidos (até 50).")
    val pix: List<@Valid PixWebhookItem>,
)

@Schema(description = "Um Pix recebido. Os demais campos do provedor são ignorados.")
data class PixWebhookItem(
    @field:JsonDeserialize(using = StrictJsonString::class)
    @field:Pattern(regexp = TXID_PATTERN)
    @field:Schema(
        description =
            "O `txid` do Pix recebido (opcional; 1 a 35 letras ou dígitos, como na API Pix do BCB). Só o de uma " +
                "cobrança (26 a 35) é verificado; sem ele, ou mais curto, o item é ignorado.",
        pattern = TXID_PATTERN,
        nullable = true,
    )
    @field:NoCardNumber
    val txid: String? = null,
)

/**
 * O `txid` (e o `data.id` do webhook do terminal) só como texto JSON (ou `null`): número, booleano, objeto ou lista
 * é corpo ilegível (`400`),
 * sem a coerção padrão do Jackson, que faria de um número de 26 a 35 dígitos um `txid` de cobrança válido. Vale só
 * para este campo; a configuração global do Jackson não muda (nota para a E12).
 */
internal class StrictJsonString : ValueDeserializer<String>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): String =
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            parser.string
        } else {
            context.handleUnexpectedToken(String::class.java, parser) as String
        }
}

/**
 * O limite do corpo dos webhooks dos provedores: até [MAX_BODY_BYTES] (16 KiB) bytes; acima, `413 PAYLOAD_TOO_LARGE`,
 * antes de o JSON ser lido. Lê no máximo um byte além do limite, com ou sem `Content-Length` (inclusive em `chunked`),
 * e entrega ao conversor uma cópia do que leu. Vale só para o [PixWebhookController] e o [TerminalWebhookController].
 */
@ControllerAdvice(assignableTypes = [PixWebhookController::class, TerminalWebhookController::class])
class PixWebhookBodyLimit : RequestBodyAdviceAdapter() {
    override fun supports(
        methodParameter: MethodParameter,
        targetType: Type,
        converterType: Class<out HttpMessageConverter<*>>,
    ): Boolean = true

    override fun beforeBodyRead(
        inputMessage: HttpInputMessage,
        parameter: MethodParameter,
        targetType: Type,
        converterType: Class<out HttpMessageConverter<*>>,
    ): HttpInputMessage {
        val bytes = inputMessage.body.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE)
        return LimitedBody(inputMessage.headers, bytes)
    }

    private class LimitedBody(
        private val headers: HttpHeaders,
        private val bytes: ByteArray,
    ) : HttpInputMessage {
        override fun getHeaders(): HttpHeaders = headers

        override fun getBody(): InputStream = ByteArrayInputStream(bytes)
    }

    companion object {
        const val MAX_BODY_BYTES = 16 * 1024
    }
}
