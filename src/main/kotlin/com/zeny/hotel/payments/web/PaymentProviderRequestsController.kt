package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.application.PaymentRequestOperationView
import com.zeny.hotel.payments.application.PaymentRequestStatusView
import com.zeny.hotel.payments.application.PaymentRequestView
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.view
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
 * Os pedidos de escrita ao provedor de pagamento (D7 da E02 do M7; o ciclo de vida é da E14): a lista, o reenvio e o
 * encerramento à mão de um pedido que falhou, como as submissões da FNRH. Exige `payments.integration.manage`. A
 * resposta não traz a referência idempotente nem o id remoto do provedor.
 */
@ApiV1Controller
@RequestMapping("/payment-provider-requests")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class PaymentProviderRequestsController(
    private val requests: PaymentRequests,
) {
    @GetMapping
    @Operation(
        operationId = "listPaymentProviderRequests",
        summary = "Listar os pedidos de escrita aos provedores de pagamento",
        description =
            "Exige `payments.integration.manage`. Paginação por cursor, do mais antigo ao mais novo; `status` filtra " +
                "por situação. Sem a referência enviada ao provedor nem o id remoto.",
    )
    fun list(
        @Parameter(description = "Só os pedidos nesta situação.")
        @RequestParam(required = false) status: PaymentRequestStatusView?,
        @Valid page: PageParams,
    ): CursorPage<PaymentProviderRequestResponse> = requests.list(status, page).map(PaymentProviderRequestResponse::of)

    @PostMapping("/{id}/retry")
    @Operation(
        operationId = "retryPaymentProviderRequest",
        summary = "Reenviar um pedido ao provedor de pagamento que falhou",
        description =
            "Exige `payments.integration.manage`. Só `FAILED` (senão 409 `PAYMENT_REQUEST_INVALID_TRANSITION`): " +
                "volta a `PENDING`, sem tentativas e já devido; com a marca de escrita em curso, o envio seguinte " +
                "consulta o provedor antes de repetir. Inexistente: 404 `PAYMENT_REQUEST_NOT_FOUND`.",
    )
    fun retry(
        @PathVariable id: UUID,
    ): PaymentProviderRequestResponse = PaymentProviderRequestResponse.of(requests.retry(id).view())

    @PostMapping("/{id}/dismiss")
    @Operation(
        operationId = "dismissPaymentProviderRequest",
        summary = "Encerrar à mão um pedido ao provedor de pagamento que falhou",
        description =
            "Exige `payments.integration.manage`. Só `FAILED` (senão 409 `PAYMENT_REQUEST_INVALID_TRANSITION`): " +
                "passa a `DISMISSED` e não é mais enviado. Inexistente: 404 `PAYMENT_REQUEST_NOT_FOUND`.",
    )
    fun dismiss(
        @PathVariable id: UUID,
    ): PaymentProviderRequestResponse = PaymentProviderRequestResponse.of(requests.dismiss(id).view())
}

@Schema(description = "Um pedido de escrita ao provedor de pagamento, sem a referência enviada nem o id remoto.")
data class PaymentProviderRequestResponse(
    val id: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "A operação. A lista pode crescer (`x-extensible-enum`).")
    val operation: PaymentRequestOperationView,
    @field:Schema(description = "Código do provedor integrado.")
    val provider: String,
    @field:Schema(description = "A intenção de pagamento do pedido.")
    val intentId: UUID,
    @field:Schema(description = "A devolução do pedido, quando ele é uma devolução.", nullable = true)
    val refundId: UUID?,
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
        fun of(view: PaymentRequestView) =
            PaymentProviderRequestResponse(
                id = view.id,
                operation = view.operation,
                provider = view.provider,
                intentId = view.intentId,
                refundId = view.refundId,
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
