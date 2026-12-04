package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.application.FinalHeldIntentView
import com.zeny.hotel.payments.application.HeldIntentMethod
import com.zeny.hotel.payments.application.HeldIntentSettlementActions
import com.zeny.hotel.payments.application.HeldIntentSettlementOutcome
import com.zeny.hotel.payments.application.HeldIntentSettlementView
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
 * A resolução das intenções seguras já finais (E40 do M7): a lista e a resolução com o caminho do dinheiro. Ler exige
 * `payments.reconciliation.manage`; resolver exige também `payments.heldIntents.resolve` (sensível) ou a aprovação de
 * um superior em `X-Approval-Token`, e `Idempotency-Key` (efeito financeiro).
 */
@ApiV1Controller
@RequestMapping("/payments/final-held-intents")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class FinalHeldIntentsController(
    private val settlements: HeldIntentSettlementActions,
) {
    @GetMapping
    @Operation(
        operationId = "listPaymentFinalHeldIntents",
        summary = "Listar as intenções seguras já finais",
        description =
            "$PERMISSION As intenções `SUCCEEDED`, `EXPIRED` ou `FAILED` que seguem seguras (`held`): o Pix " +
                "encerrado com dinheiro sem dono e a venda Smart POS segurada depois de final, sem resolução, da " +
                "mais nova à mais antiga, por cursor, com o motivo e a situação.",
    )
    fun list(
        @Valid page: PageParams,
    ): CursorPage<FinalHeldIntentResponse> = settlements.list(page).map(FinalHeldIntentResponse::of)

    @PostMapping("/{intentId}/settlement")
    @Idempotent
    @Operation(
        operationId = "settlePaymentFinalHeldIntent",
        summary = "Resolver uma intenção segura já final, com o caminho do dinheiro",
        description =
            "$PERMISSION Exige `Idempotency-Key` e `payments.heldIntents.resolve` ou a aprovação de um superior " +
                "(`X-Approval-Token`; sem nenhum dos dois, 403 `APPROVAL_REQUIRED`). Grava a resolução com o motivo, " +
                "tira o `held` e não muda a intenção. O desfecho (`outcome`) é do servidor: no Pix, sempre " +
                "`RETURNED_OUTSIDE` (o dinheiro sem dono foi devolvido pelo banco, fora do servidor); no Smart POS, " +
                "pela consulta ao adquirente: `CLEARED` (a venda confere, ou a order foi cancelada ou recusada sem " +
                "pagamento) ou `RETURNED_OUTSIDE` (a order foi reembolsada no terminal sem devolução nossa; na venda " +
                "confirmada, o reembolso manual da conta registra a devolução, e o estorno integrado segue " +
                "recusado). " +
                "Aprovada e não devolvida, ou ainda aberta: 422 `HELD_INTENT_ORDER_NOT_FINAL` (estorne ou cancele no " +
                "terminal e repita); a order que não casa ou a resposta que não se entende: 422 " +
                "`HELD_INTENT_PROOF_MISMATCH`; a consulta que falha: 502 `HELD_INTENT_CONSULTATION_FAILED`, guardado " +
                "24 h pela `Idempotency-Key` (repetir exige chave nova). Intenção inexistente: 404 " +
                "`PAYMENT_INTENT_NOT_FOUND`; não segura ou ainda pendente: 422 `PAYMENT_INTENT_NOT_HELD`; já " +
                "resolvida (inclusive a corrida): 409 `PAYMENT_INTENT_ALREADY_RESOLVED`. As recusas de regra não " +
                "consomem o token.",
    )
    fun settle(
        @PathVariable intentId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: SettleFinalHeldIntentRequest,
    ): HeldIntentSettlementResponse =
        HeldIntentSettlementResponse.of(settlements.settle(PaymentIntentId(intentId), request.reason, approvalToken))
}

@Schema(description = "O motivo da resolução de uma intenção segura já final.")
data class SettleFinalHeldIntentRequest(
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "Uma intenção segura já final, à espera de resolução.")
data class FinalHeldIntentResponse(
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
    @field:ExtensibleEnum
    @field:Schema(description = "A situação final da intenção. $UNKNOWN")
    val status: PaymentIntentStatus,
    val amount: Money,
    val createdAt: Instant,
) {
    companion object {
        fun of(view: FinalHeldIntentView) =
            FinalHeldIntentResponse(
                view.intentId,
                view.provider.value,
                view.method,
                view.holdReason,
                view.status,
                view.amount,
                view.createdAt,
            )
    }
}

@Schema(description = "A resolução de uma intenção segura já final.")
data class HeldIntentSettlementResponse(
    val intentId: UUID,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "O caminho do dinheiro: `CLEARED` (nada a devolver) ou `RETURNED_OUTSIDE` (devolvido fora do " +
                "servidor). $UNKNOWN",
    )
    val outcome: HeldIntentSettlementOutcome,
    @field:ExtensibleEnum
    @field:Schema(description = "A situação da intenção, que a resolução não muda. $UNKNOWN")
    val status: PaymentIntentStatus,
    val resolvedAt: Instant,
    @field:Schema(description = "Quem aprovou, se foi por token de superior.", nullable = true)
    val approvedBy: UUID?,
) {
    companion object {
        fun of(view: HeldIntentSettlementView) =
            HeldIntentSettlementResponse(
                view.intentId,
                view.outcome,
                view.intentStatus,
                view.resolvedAt,
                view.approvedBy,
            )
    }
}
