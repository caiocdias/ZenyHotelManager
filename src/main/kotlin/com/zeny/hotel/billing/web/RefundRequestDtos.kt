package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.RefundProviderStatus
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.RefundSending
import com.zeny.hotel.billing.application.RefundRequestProvider
import com.zeny.hotel.billing.application.RefundRequestView
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.util.UUID

private const val MAX_REASON_LENGTH = 200

@Schema(
    description =
        "O pedido de reembolso integrado de um recebimento que entrou pelo provedor (Pix, cartão Smart POS ou cartão " +
            "TEF). Os três campos são exigidos. O estorno de cartão é só total (`amount` igual ao recebimento).",
)
data class RequestRefundRequest(
    @field:Schema(description = "O recebimento a devolver, desta conta (de outra conta: 400 `UNKNOWN_PAYMENT`).")
    @field:NotNull
    val paymentId: UUID?,
    @field:Schema(
        description = "Valor a devolver (0,01 até o reembolsável do recebimento), texto decimal com até 2 casas.",
        example = "50.00",
    )
    @field:NotNull
    val amount: Money?,
    @field:Schema(
        description = "Motivo (até 200 caracteres). Fica no reembolso registrado; nunca na trilha nem na resposta.",
        example = "Hóspede desistiu da reserva",
    )
    @field:NotBlank
    @field:Size(max = MAX_REASON_LENGTH)
    @field:NoCardNumber
    val reason: String?,
)

@Schema(description = "A devolução do pedido no provedor (a situação dela e a do envio).")
data class RefundRequestProviderResponse(
    @field:Schema(
        description =
            "A situação da devolução no provedor: `REQUESTED` (pedida), `SUCCEEDED` (confirmada) ou `FAILED` " +
                "(recusada). A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val refundStatus: RefundProviderStatus,
    @field:Schema(
        description =
            "A situação do envio ao provedor: `PENDING` (o job repete o envio), `SENT`, `FAILED`, `DISMISSED` ou " +
                "`CLIENT_REPORT` (o estorno do cartão TEF: nada é enviado; o terminal estorna e o cliente reporta o " +
                "resultado em `card-result` antes de `expiresAt`). A lista pode crescer (`x-extensible-enum`): trate " +
                "um valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val sending: RefundSending,
    @field:Schema(
        description =
            "O prazo para reportar o resultado do estorno no terminal (só em `CLIENT_REPORT`); passado o prazo sem " +
                "reporte, o estorno é recusado e o valor volta ao reembolsável.",
        nullable = true,
    )
    val expiresAt: Instant? = null,
) {
    companion object {
        fun of(provider: RefundRequestProvider) =
            RefundRequestProviderResponse(provider.refundStatus, provider.sending, provider.expiresAt)
    }
}

@Schema(description = "Um pedido de reembolso integrado na conta. Sem o motivo e sem dado do provedor.")
data class RefundRequestResponse(
    val id: UUID,
    val folioId: UUID,
    @field:Schema(description = "O recebimento original.")
    val paymentId: UUID,
    @field:Schema(description = "A forma do recebimento original (trate um valor desconhecido sem falhar).")
    @field:ExtensibleEnum
    val method: PaymentMethod,
    val amount: Money,
    @field:Schema(description = "O recebimento original é um depósito (o reembolso repete a marca).")
    val deposit: Boolean,
    @field:Schema(
        description =
            "`AWAITING_REFUND` (a devolução foi pedida), `UNALLOCATED` (confirmada e à espera da alocação), " +
                "`RECORDED` (virou o reembolso da conta) ou `FAILED` (o provedor recusou; o valor volta ao " +
                "reembolsável). A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val status: RefundRequestState,
    @field:Schema(description = "Quem pediu (o turno de caixa dele recebe o reembolso).")
    val requestedBy: UUID,
    val requestedAt: Instant,
    @field:Schema(description = "A aprovação de superior que autorizou o pedido, se houve.", nullable = true)
    val approvalId: UUID?,
    @field:Schema(description = "O superior que aprovou, se houve.", nullable = true)
    val approvedBy: UUID?,
    @field:Schema(
        description = "Quando o provedor confirmou ou recusou a devolução (nulo enquanto `AWAITING_REFUND`).",
        nullable = true,
    )
    val settledAt: Instant?,
    @field:Schema(description = "O código estável da recusa do provedor (só em `FAILED`).", nullable = true)
    val failureCode: String?,
    @field:Schema(description = "O reembolso registrado na conta (só em `RECORDED`).", nullable = true)
    val refundPaymentId: UUID?,
    @field:Schema(description = "A devolução no provedor (nulo se ela não existe mais).", nullable = true)
    val provider: RefundRequestProviderResponse?,
) {
    companion object {
        fun of(view: RefundRequestView) =
            RefundRequestResponse(
                view.id.value,
                view.folioId.value,
                view.paymentId.value,
                view.method,
                view.amount,
                view.deposit,
                view.status,
                view.requestedBy.value,
                view.requestedAt,
                view.approvalId,
                view.approvedBy?.value,
                view.settledAt,
                view.failureCode,
                view.refundPaymentId?.value,
                view.provider?.let(RefundRequestProviderResponse::of),
            )
    }
}
