package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.application.CardAuthorizationRequestOperationView
import com.zeny.hotel.payments.application.CardAuthorizationRequestView
import com.zeny.hotel.payments.application.CardAuthorizationRequests
import com.zeny.hotel.payments.application.PaymentRequestStatusView
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.time.Instant
import java.util.UUID

/**
 * Os pedidos de escrita ao provedor de cartão com dono pré-autorização (o início e o cancelamento da order, D7 da E26
 * do M7): a lista, o reenvio e o encerramento à mão de um pedido que falhou, como os pedidos de intenção. Exige
 * `payments.integration.manage`. A resposta não traz a referência idempotente nem o id da order.
 */
@ApiV1Controller
@RequestMapping("/card-authorization-provider-requests")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class CardAuthorizationProviderRequestsController(
    private val requests: CardAuthorizationRequests,
) {
    @GetMapping
    @Operation(
        operationId = "listCardAuthorizationProviderRequests",
        summary = "Listar os pedidos de escrita ao provedor de cartão das pré-autorizações",
        description =
            "Exige `payments.integration.manage`. Paginação por cursor, do mais antigo ao mais novo; `status` filtra " +
                "por situação. Sem a referência enviada ao provedor nem o id da order.",
    )
    fun list(
        @Parameter(description = "Só os pedidos nesta situação.")
        @RequestParam(required = false) status: PaymentRequestStatusView?,
        @Valid page: PageParams,
    ): CursorPage<CardAuthorizationProviderRequestResponse> =
        requests.list(status, page).map(CardAuthorizationProviderRequestResponse::of)

    @PostMapping("/{id}/retry")
    @Operation(
        operationId = "retryCardAuthorizationProviderRequest",
        summary = "Reenviar um pedido ao provedor de cartão da pré-autorização que falhou",
        description =
            "Exige `payments.integration.manage`. Só `FAILED` (senão 409 `PAYMENT_REQUEST_INVALID_TRANSITION`): " +
                "volta a `PENDING`, sem tentativas e já devido; com a marca de escrita em curso, o envio seguinte " +
                "consulta o provedor antes de repetir. Inexistente ou de intenção: 404 `PAYMENT_REQUEST_NOT_FOUND`.",
    )
    fun retry(
        @PathVariable id: UUID,
    ): CardAuthorizationProviderRequestResponse = CardAuthorizationProviderRequestResponse.of(requests.retry(id))

    @PostMapping("/{id}/dismiss")
    @Operation(
        operationId = "dismissCardAuthorizationProviderRequest",
        summary = "Encerrar à mão um pedido ao provedor de cartão da pré-autorização que falhou",
        description =
            "Exige `payments.integration.manage`. Só `FAILED` (senão 409 `PAYMENT_REQUEST_INVALID_TRANSITION`): " +
                "passa a `DISMISSED` e não é mais enviado. Inexistente ou de intenção: 404 " +
                "`PAYMENT_REQUEST_NOT_FOUND`.",
    )
    fun dismiss(
        @PathVariable id: UUID,
    ): CardAuthorizationProviderRequestResponse = CardAuthorizationProviderRequestResponse.of(requests.dismiss(id))
}

@Schema(
    description = "Um pedido de escrita ao provedor de cartão de uma pré-autorização, sem a referência nem a order.",
)
data class CardAuthorizationProviderRequestResponse(
    val id: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "A operação. A lista pode crescer (`x-extensible-enum`).")
    val operation: CardAuthorizationRequestOperationView,
    @field:Schema(description = "Código do provedor integrado.")
    val provider: String,
    @field:Schema(description = "A pré-autorização do pedido.")
    val authorizationId: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "A situação. A lista pode crescer (`x-extensible-enum`).")
    val status: PaymentRequestStatusView,
    val attempts: Int,
    val nextAttemptAt: Instant,
    @field:Schema(
        description = "Se há uma escrita em curso ou de resultado incerto: o envio consulta antes de repetir.",
    )
    val inFlight: Boolean,
    @field:Schema(
        description = "Código estável da última falha (o nome da falha do provedor ou um código local).",
        nullable = true,
    )
    val lastFailure: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    @field:Schema(nullable = true)
    val sentAt: Instant?,
) {
    companion object {
        fun of(view: CardAuthorizationRequestView) =
            CardAuthorizationProviderRequestResponse(
                id = view.id,
                operation = view.operation,
                provider = view.provider,
                authorizationId = view.authorizationId,
                status = view.status,
                attempts = view.attempts,
                nextAttemptAt = view.nextAttemptAt,
                inFlight = view.inFlight,
                lastFailure = view.lastFailure,
                createdAt = view.createdAt,
                updatedAt = view.updatedAt,
                sentAt = view.sentAt,
            )
    }
}
