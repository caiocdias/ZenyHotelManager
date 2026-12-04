package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentProviderSettingsCommand
import com.zeny.hotel.payments.application.PaymentProviderSettingsService
import com.zeny.hotel.payments.application.PaymentProviderSettingsView
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.ETags
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.NoCardNumber
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping

private const val UNKNOWN = "A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar."
private const val CODE_PATTERN = "^[A-Z][A-Z0-9_]{0,29}$"
private const val CODE_DESCRIPTION =
    "Código do provedor integrado (maiúsculas, dígitos e `_`, até 30). Sem adaptador integrado com ele, inclusive o " +
        "`MANUAL`: 404 `PAYMENT_PROVIDER_NOT_FOUND`."

/**
 * A configuração e a credencial de cada provedor de pagamento integrado (D6 da E01 do M7). Consultar e editar exigem
 * `payments.settings.manage`; a edição e a limpeza pedem o `If-Match` da última leitura (ausente: 428; outra versão:
 * 412). O segredo nunca volta (só `secretSet`).
 */
@ApiV1Controller
@RequestMapping("/payment-providers/{code}/settings")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class PaymentProviderSettingsController(
    private val settings: PaymentProviderSettingsService,
) {
    @GetMapping
    @Operation(
        operationId = "getPaymentProviderSettings",
        summary = "Consultar a configuração de um provedor de pagamento",
        description =
            "Exige `payments.settings.manage`. O segredo nunca volta (só `secretSet`). O `ETag` vai no `If-Match` da " +
                "edição e da limpeza.",
    )
    fun get(
        @Parameter(description = CODE_DESCRIPTION) @PathVariable @Pattern(regexp = CODE_PATTERN) code: String,
    ): ResponseEntity<PaymentProviderSettingsResponse> = ok(settings.settings(PaymentProviderCode(code)))

    @PutMapping
    @Operation(
        operationId = "updatePaymentProviderSettings",
        summary = "Editar a configuração de um provedor de pagamento",
        description =
            "Exige `payments.settings.manage` e o `If-Match`. Sem `clientSecret`, o segredo atual é mantido; um " +
                "segredo em branco é 400 no campo. Trocar de ambiente sem informar o segredo: 422 " +
                "`PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE`. Ligar sem `clientId` ou segredo: 422 " +
                "`PAYMENT_PROVIDER_SETTINGS_INCOMPLETE`. Ambiente que o adaptador não aceita (o provedor falso " +
                "recusa `PRODUCTION`): 422 `PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED`.",
    )
    fun update(
        @Parameter(description = CODE_DESCRIPTION) @PathVariable @Pattern(regexp = CODE_PATTERN) code: String,
        @RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?,
        @Valid @RequestBody request: PaymentProviderSettingsRequest,
    ): ResponseEntity<PaymentProviderSettingsResponse> =
        ok(settings.update(PaymentProviderCode(code), ETags.expectedVersion(ifMatch), request.toCommand()))

    @PostMapping("/clear-credentials")
    @Operation(
        operationId = "clearPaymentProviderCredentials",
        summary = "Limpar a credencial de um provedor de pagamento",
        description =
            "Exige `payments.settings.manage` e o `If-Match` (ausente: 428; outra versão: 412). Apaga o `clientId` e " +
                "o segredo e desliga o provedor; mantém o ambiente. Religar exige uma nova credencial (422 " +
                "`PAYMENT_PROVIDER_SETTINGS_INCOMPLETE`). Repetir sobre uma configuração vazia é `200` e mantém o " +
                "`ETag`.",
    )
    fun clearCredentials(
        @Parameter(description = CODE_DESCRIPTION) @PathVariable @Pattern(regexp = CODE_PATTERN) code: String,
        @RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?,
    ): ResponseEntity<PaymentProviderSettingsResponse> =
        ok(settings.clearCredentials(PaymentProviderCode(code), ETags.expectedVersion(ifMatch)))

    @PostMapping("/webhook-secret")
    @Operation(
        operationId = "generatePaymentProviderWebhookSecret",
        summary = "Gerar o segredo do webhook de um provedor de pagamento",
        description =
            "Exige `payments.settings.manage` e o `If-Match` (ausente: 428; outra versão: 412). Gera um segredo novo " +
                "(`zpw_…`) para o provedor enviar no `Authorization: Bearer` do webhook (`paymentsWebhookToken`), " +
                "que invalida o anterior. O segredo vem **só nesta resposta** (`Cache-Control: no-store`): o " +
                "servidor guarda só o hash, e a leitura da configuração mostra só `webhookSecretSet`. O " +
                "`clear-credentials` " +
                "também o apaga. Sem `Idempotency-Key`: a resposta guardada traria o segredo em claro; repetir gera " +
                "outro (e o `If-Match` antigo recebe 412). Provedor que não recebe webhook (o `ITAU`, que " +
                "confirma só pela consulta): 422 `PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED`.",
        responses = [
            ApiResponse(
                responseCode = "201",
                description = "Segredo gerado, com o `ETag` novo da configuração.",
                content = [Content(schema = Schema(implementation = PaymentWebhookSecretResponse::class))],
            ),
        ],
    )
    fun generateWebhookSecret(
        @Parameter(description = CODE_DESCRIPTION) @PathVariable @Pattern(regexp = CODE_PATTERN) code: String,
        @RequestHeader(HttpHeaders.IF_MATCH, required = false) ifMatch: String?,
    ): ResponseEntity<PaymentWebhookSecretResponse> {
        val generated = settings.generateWebhookSecret(PaymentProviderCode(code), ETags.expectedVersion(ifMatch))
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .eTag(ETags.of(generated.version))
            .cacheControl(CacheControl.noStore())
            .body(PaymentWebhookSecretResponse(generated.secret))
    }

    private fun ok(view: PaymentProviderSettingsView): ResponseEntity<PaymentProviderSettingsResponse> =
        ResponseEntity.ok().eTag(ETags.of(view.version)).body(PaymentProviderSettingsResponse.of(view))
}

@Schema(description = "A configuração de um provedor de pagamento integrado.")
data class PaymentProviderSettingsRequest(
    @field:Schema(
        description = "Ambiente do provedor. Trocá-lo exige informar o segredo de novo.",
        example = "HOMOLOGATION",
    )
    val environment: PaymentProviderEnvironment,
    @field:Size(max = MAX_TEXT)
    @field:Schema(description = "Identificador do cliente no provedor.", nullable = true)
    @field:NoCardNumber
    val clientId: String?,
    @field:Schema(
        description = "Segredo do cliente no provedor. Ausente: mantém o atual. Em branco: 400.",
        nullable = true,
        writeOnly = true,
    )
    @field:Size(max = MAX_TEXT)
    @field:Pattern(regexp = "[\\s\\S]*\\S[\\s\\S]*")
    @field:NoCardNumber
    val clientSecret: String?,
    @field:Schema(description = "Liga o provedor; exige `clientId` e segredo.")
    val enabled: Boolean,
) {
    fun toCommand() = PaymentProviderSettingsCommand(environment, clientId, clientSecret, enabled)

    /** Sem `clientId` nem segredo. */
    override fun toString(): String = "PaymentProviderSettingsRequest(environment=$environment, enabled=$enabled)"

    private companion object {
        const val MAX_TEXT = 500
    }
}

@Schema(description = "A configuração de um provedor de pagamento integrado. Nunca traz o segredo.")
data class PaymentProviderSettingsResponse(
    @field:Schema(description = "Código do provedor.", example = "FAKE_PSP")
    val code: String,
    @field:ExtensibleEnum
    @field:Schema(description = "Ambiente do provedor. $UNKNOWN")
    val environment: PaymentProviderEnvironment,
    @field:Schema(description = "Identificador do cliente no provedor.")
    val clientId: String?,
    @field:Schema(description = "Se há um segredo gravado.")
    val secretSet: Boolean,
    val enabled: Boolean,
    @field:Schema(description = "Se há um segredo do webhook gerado. O segredo em si nunca volta.")
    val webhookSecretSet: Boolean,
) {
    /** Sem `clientId`. */
    override fun toString(): String =
        "PaymentProviderSettingsResponse(code=$code, environment=$environment, enabled=$enabled)"

    companion object {
        fun of(view: PaymentProviderSettingsView) =
            PaymentProviderSettingsResponse(
                code = view.code.value,
                environment = view.environment,
                clientId = view.clientId,
                secretSet = view.secretSet,
                enabled = view.enabled,
                webhookSecretSet = view.webhookSecretSet,
            )
    }
}

@Schema(description = "O segredo do webhook de um provedor, mostrado uma única vez.")
data class PaymentWebhookSecretResponse(
    @field:Schema(
        description =
            "O segredo, para o provedor enviar como `Authorization: Bearer <segredo>` no webhook. Não se recupera " +
                "depois: guarde-o agora.",
        example = "zpw_…",
    )
    val secret: String,
) {
    /** Sem o segredo. */
    override fun toString(): String = "PaymentWebhookSecretResponse"
}
