package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.TerminalWebhooks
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
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import tools.jackson.databind.annotation.JsonDeserialize

private const val ORDER_ID_PATTERN = "^[A-Za-z0-9]{1,40}$"

/**
 * O webhook do terminal dos provedores de pagamento (D1 da E22 do M7), autenticado pelo mesmo segredo do webhook do
 * provedor do Pix (realm `payments-webhook`, `paymentsWebhookToken`), nunca por usuário. O corpo é só um aviso: a
 * confirmação vem da consulta da order ao provedor (a verificação da E18), depois da resposta. Tudo sob
 * `/payments/webhooks/` é só do realm.
 */
@ApiV1Controller
@RequestMapping("/payments/webhooks/{code}")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class TerminalWebhookController(
    private val webhooks: TerminalWebhooks,
) {
    @PostMapping("/terminal")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(
        operationId = "receiveTerminalWebhook",
        summary = "Receber o aviso de order do terminal do provedor",
        description =
            "Chamado pelo provedor de pagamento, com o segredo do webhook dele (`paymentsWebhookToken`, o mesmo do " +
                "Pix, gerado em `/payment-providers/{code}/settings/webhook-secret`). Só o `data.id` do corpo é lido " +
                "(o resto é ignorado): a operação de terminal pendente do provedor com essa order é verificada pela " +
                "consulta da order ao provedor, depois da resposta; nada é confirmado pelo corpo. Corpo sem `data`, " +
                "com `data` nulo ou sem `data.id`, ou com id fora do formato de order (`ORD` mais letras " +
                "maiúsculas ou dígitos), é ignorado. A resposta é `204` com o corpo válido, exista ou não a " +
                "operação. " +
                "Segredo ausente, errado ou trocado: 401 `UNAUTHENTICATED`. Segredo de outro provedor: 403 " +
                "`ACCESS_DENIED`. Corpo ilegível ou `data.id` que não é texto de 1 a 40 letras ou dígitos: 400. " +
                "Corpo acima de 16 KiB: 413 `PAYLOAD_TOO_LARGE`.",
        responses = [ApiResponse(responseCode = "204", description = "Aviso recebido.")],
    )
    fun receive(
        @Parameter(description = "Código do provedor que avisa.")
        @PathVariable
        @Pattern(regexp = "^[A-Z][A-Z0-9_]{0,29}$")
        code: String,
        @AuthenticationPrincipal principal: ServicePrincipal,
        @Valid @RequestBody request: TerminalWebhookRequest,
    ) {
        webhooks.receive(principal, PaymentProviderCode(code), listOfNotNull(request.data?.id))
    }
}

@Schema(description = "O aviso de order recebido, no formato da notificação do provedor. Só o `data.id` é lido.")
data class TerminalWebhookRequest(
    @field:Valid
    @field:Schema(description = "A order avisada (opcional; sem ela, o aviso é ignorado).", nullable = true)
    val data: TerminalWebhookData? = null,
)

@Schema(description = "A order do aviso. Os demais campos do provedor são ignorados.")
data class TerminalWebhookData(
    @field:JsonDeserialize(using = StrictJsonString::class)
    @field:Pattern(regexp = ORDER_ID_PATTERN)
    @field:Schema(
        description =
            "O id da order avisada (opcional; 1 a 40 letras ou dígitos). Só o de uma order do formato do " +
                "adquirente (`ORD` mais letras maiúsculas ou dígitos) é verificado; fora dele, o aviso é ignorado.",
        pattern = ORDER_ID_PATTERN,
        nullable = true,
    )
    @field:NoCardNumber
    val id: String? = null,
)
