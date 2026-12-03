package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.application.HeldIntentAction
import com.zeny.hotel.payments.application.HeldIntentActions
import com.zeny.hotel.payments.application.HeldIntentMethod
import com.zeny.hotel.payments.application.HeldIntentResolutionView
import com.zeny.hotel.payments.application.HeldIntentView
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.shared.APPROVAL_TOKEN_HEADER
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Idempotent
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import java.time.Instant
import java.util.UUID

private const val UNKNOWN = "A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar."
private const val PERMISSION = "Exige `payments.reconciliation.manage`."

/**
 * A resolução das intenções de venda seguras (E29 do M7, D8): a lista, a confirmação e o encerramento. Ler exige
 * `payments.reconciliation.manage`; resolver exige também `payments.heldIntents.resolve` (sensível) ou a aprovação de
 * um superior em `X-Approval-Token`, e `Idempotency-Key` (efeito financeiro).
 */
@ApiV1Controller
@RequestMapping("/payments/held-intents")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class HeldIntentsController(
    private val held: HeldIntentActions,
) {
    @GetMapping
    @Operation(
        operationId = "listPaymentHeldIntents",
        summary = "Listar as intenções de venda seguras",
        description =
            "$PERMISSION As intenções de venda `PENDING` seguras por divergência (o dinheiro pode ter chegado, à " +
                "espera da conciliação) e ainda sem resolução, da mais nova à mais antiga, por cursor, com o motivo.",
    )
    fun list(
        @Valid page: PageParams,
    ): CursorPage<HeldIntentResponse> = held.list(page).map(HeldIntentResponse::of)

    @PostMapping("/{intentId}/confirmation")
    @Idempotent
    @Operation(
        operationId = "confirmPaymentHeldIntent",
        summary = "Confirmar uma intenção de venda segura com a prova da conciliação",
        description =
            "$PERMISSION Exige `Idempotency-Key` e `payments.heldIntents.resolve` ou a aprovação de um superior " +
                "(`X-Approval-Token`; sem nenhum dos dois, 403 `APPROVAL_REQUIRED`). A intenção vira `SUCCEEDED` com " +
                "o valor dela, o `endToEndId` e o instante do item (limitado à vida da intenção), e o " +
                "`PaymentSucceeded` sai pelo outbox: o recebimento entra no turno do operador ou fica a alocar. O " +
                "item `reconciliationItemId` tem de ser de uma execução da porta do provedor da intenção (nunca o " +
                "extrato), com a nossa referência e o valor dela e sem pagar outra intenção: senão 422 " +
                "`HELD_INTENT_PROOF_MISMATCH`, sem consumir o token. Item inexistente: 400 " +
                "`HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM`; intenção inexistente: 404 " +
                "`PAYMENT_INTENT_NOT_FOUND`; não segura ou já final: 422 `PAYMENT_INTENT_NOT_HELD`; já resolvida " +
                "(inclusive a corrida): 409 `PAYMENT_INTENT_ALREADY_RESOLVED`. No Smart POS, o servidor consulta " +
                "antes o adquirente (a order gravada, ou a busca pela referência): a venda é gravada pelos dados " +
                "da consulta, que tem de achar exatamente uma order aprovada que casa (senão 422 " +
                "`HELD_INTENT_PROOF_MISMATCH`); a consulta que falha é 502 `HELD_INTENT_CONSULTATION_FAILED`, " +
                "guardado 24 h pela `Idempotency-Key` (repetir exige chave nova).",
    )
    fun confirm(
        @PathVariable intentId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: ConfirmHeldIntentRequest,
    ): HeldIntentResolutionResponse =
        HeldIntentResolutionResponse.of(
            held.confirm(PaymentIntentId(intentId), request.reconciliationItemId, request.reason, approvalToken),
        )

    @PostMapping("/{intentId}/closure")
    @Idempotent
    @Operation(
        operationId = "closePaymentHeldIntent",
        summary = "Encerrar uma intenção de venda segura com a prova da conciliação",
        description =
            "$PERMISSION Exige `Idempotency-Key` e `payments.heldIntents.resolve` ou a aprovação de um superior " +
                "(`X-Approval-Token`; sem nenhum dos dois, 403 `APPROVAL_REQUIRED`). A intenção vira `FAILED` com " +
                "`HELD_INTENT_CLOSED` e o `PaymentFailed` sai pelo outbox, sem alterar a intenção além disso nem as " +
                "divergências. A execução `reconciliationRunId` tem de ser da porta do provedor da intenção (nunca o " +
                "extrato), cobrir a vida dela e não ter transação que a pague: senão 422 " +
                "`HELD_INTENT_PROOF_MISMATCH`, sem consumir o token. Execução inexistente: 400 " +
                "`HELD_INTENT_UNKNOWN_RECONCILIATION_RUN`; intenção inexistente: 404 `PAYMENT_INTENT_NOT_FOUND`; não " +
                "segura ou já final: 422 `PAYMENT_INTENT_NOT_HELD`; já resolvida (inclusive a corrida): 409 " +
                "`PAYMENT_INTENT_ALREADY_RESOLVED`. No Smart POS, o servidor consulta antes o adquirente: toda order " +
                "achada tem de estar cancelada, expirada ou recusada, sem pagamento (senão 422 " +
                "`HELD_INTENT_ORDER_NOT_FINAL`; nenhum cancelamento é pedido: quem cancela é o operador, no " +
                "terminal); a consulta que falha é 502 `HELD_INTENT_CONSULTATION_FAILED`, guardado 24 h pela " +
                "`Idempotency-Key` (repetir exige chave nova).",
    )
    fun close(
        @PathVariable intentId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: CloseHeldIntentRequest,
    ): HeldIntentResolutionResponse =
        HeldIntentResolutionResponse.of(
            held.close(PaymentIntentId(intentId), request.reconciliationRunId, request.reason, approvalToken),
        )
}

@Schema(description = "A prova e o motivo da confirmação de uma intenção de venda segura.")
data class ConfirmHeldIntentRequest(
    @field:Schema(description = "O item da conciliação (de execução pela porta do provedor) que prova o pagamento.")
    val reconciliationItemId: UUID,
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "A prova e o motivo do encerramento de uma intenção de venda segura.")
data class CloseHeldIntentRequest(
    @field:Schema(
        description = "A execução da conciliação (pela porta do provedor) que prova que nenhuma transação paga.",
    )
    val reconciliationRunId: UUID,
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "Uma intenção de venda segura, à espera de resolução.")
data class HeldIntentResponse(
    val intentId: UUID,
    val provider: String,
    @field:ExtensibleEnum
    @field:Schema(description = "Como se paga: `PIX` ou `SMART_POS`. $UNKNOWN")
    val method: HeldIntentMethod,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "Por que está segura: `AMOUNT_MISMATCH` e `DUPLICATE_END_TO_END_ID` (Pix); `MISMATCH`, `UNKNOWN_STATE` e " +
                "`ORDER_NOT_RECORDED` (Smart POS). $UNKNOWN",
    )
    val holdReason: HeldReason,
    val amount: Money,
    val createdAt: Instant,
    @field:Schema(nullable = true)
    val expiresAt: Instant?,
) {
    companion object {
        fun of(view: HeldIntentView) =
            HeldIntentResponse(
                view.intentId,
                view.provider.value,
                view.method,
                view.holdReason,
                view.amount,
                view.createdAt,
                view.expiresAt,
            )
    }
}

@Schema(description = "A resolução de uma intenção de venda segura.")
data class HeldIntentResolutionResponse(
    val intentId: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "O que se decidiu: `CONFIRMED` ou `CLOSED`. $UNKNOWN")
    val action: HeldIntentAction,
    @field:ExtensibleEnum
    @field:Schema(description = "A situação da intenção depois da resolução. $UNKNOWN")
    val status: PaymentIntentStatus,
    val resolvedAt: Instant,
    @field:Schema(description = "Quem aprovou, se foi por token de superior.", nullable = true)
    val approvedBy: UUID?,
) {
    companion object {
        fun of(view: HeldIntentResolutionView) =
            HeldIntentResolutionResponse(view.intentId, view.action, view.status, view.resolvedAt, view.approvedBy)
    }
}
