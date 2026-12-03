package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.application.HeldCardAuthorizationAction
import com.zeny.hotel.payments.application.HeldCardAuthorizationActions
import com.zeny.hotel.payments.application.HeldCardAuthorizationResolutionView
import com.zeny.hotel.payments.application.HeldCardAuthorizationView
import com.zeny.hotel.payments.application.TerminalHoldReason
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
private const val RESOLVE =
    "Exige `Idempotency-Key` e `payments.heldIntents.resolve` ou a aprovação de um superior (`X-Approval-Token`; sem " +
        "nenhum dos dois, 403 `APPROVAL_REQUIRED`, antes de qualquer consulta)."
private const val PROOF =
    "A execução `reconciliationRunId` tem de ser da porta do provedor da pré-autorização (nunca o extrato) e cobrir " +
        "do início dela ao fim da janela do pedido; senão 422 `HELD_INTENT_PROOF_MISMATCH`, sem consumir o token. " +
        "Execução inexistente: 400 `HELD_INTENT_UNKNOWN_RECONCILIATION_RUN`; pré-autorização Smart POS inexistente: " +
        "404 `CARD_AUTHORIZATION_NOT_FOUND`; não segura (inclusive já resolvida): 422 `CARD_AUTHORIZATION_NOT_HELD`. " +
        "O servidor consulta antes o adquirente (a order gravada, ou a busca pela referência); a consulta que " +
        "falha é " +
        "502 `HELD_INTENT_CONSULTATION_FAILED`, guardado 24 h pela `Idempotency-Key` (repetir exige chave nova)."

/**
 * A resolução das pré-autorizações Smart POS seguras (E30 do M7): a lista, a confirmação e o encerramento. Ler exige
 * `payments.reconciliation.manage`; resolver exige também `payments.heldIntents.resolve` (sensível) ou a aprovação de
 * um superior em `X-Approval-Token`, e `Idempotency-Key` (efeito financeiro e externo).
 */
@ApiV1Controller
@RequestMapping("/payments/held-card-authorizations")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class HeldCardAuthorizationsController(
    private val held: HeldCardAuthorizationActions,
) {
    @GetMapping
    @Operation(
        operationId = "listPaymentHeldCardAuthorizations",
        summary = "Listar as pré-autorizações Smart POS seguras",
        description =
            "$PERMISSION As pré-autorizações (cauções) Smart POS que a verificação segurou por divergência (a order " +
                "não casou, não se entendeu ou não foi gravada), à espera da conciliação, da mais nova à mais " +
                "antiga, por cursor: o motivo, a situação gravada e se há captura ou liberação pedida. Enquanto " +
                "segura, a pré-autorização não é verificada, capturada nem liberada.",
    )
    fun list(
        @Valid page: PageParams,
    ): CursorPage<HeldCardAuthorizationResponse> = held.list(page).map(HeldCardAuthorizationResponse::of)

    @PostMapping("/{authorizationId}/confirmation")
    @Idempotent
    @Operation(
        operationId = "confirmPaymentHeldCardAuthorization",
        summary = "Confirmar uma pré-autorização segura pelo que a order mostra",
        description =
            "$PERMISSION $RESOLVE A order tem de ser exatamente a gravada (nossa referência, nosso terminal, o " +
                "valor pré-autorizado, captura manual). Autorizada, sem `reconciliationItemId` e sem transação de " +
                "cartão da nossa referência na execução: a pendente vira `AUTHORIZED`, e a autorizada segue " +
                "`AUTHORIZED`, com a captura pendente (que não aconteceu) falha, aceitando captura e liberação de " +
                "novo. Capturada pela captura pendente, com o `reconciliationItemId` da transação que a prova (o " +
                "mesmo pagamento e o valor capturado): vira `CAPTURED`, a sobra é liberada e o recebimento do " +
                "capturado entra na conta. A order ainda não autorizada, ou autorizada com a liberação já pedida ou " +
                "a pré-autorização vencida: 422 `HELD_INTENT_ORDER_NOT_FINAL` (cancele no terminal e encerre); a " +
                "order não gravada (`ORDER_NOT_RECORDED`) ou qualquer outra divergência: 422 " +
                "`HELD_INTENT_PROOF_MISMATCH`. Item inexistente: 400 `HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM`. $PROOF",
    )
    fun confirm(
        @PathVariable authorizationId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: ConfirmHeldCardAuthorizationRequest,
    ): HeldCardAuthorizationResolutionResponse =
        HeldCardAuthorizationResolutionResponse.of(
            held.confirm(
                CardAuthorizationId(authorizationId),
                request.reconciliationRunId,
                request.reconciliationItemId,
                request.reason,
                approvalToken,
            ),
        )

    @PostMapping("/{authorizationId}/closure")
    @Idempotent
    @Operation(
        operationId = "closePaymentHeldCardAuthorization",
        summary = "Encerrar uma pré-autorização segura: nada ficou retido no cartão",
        description =
            "$PERMISSION $RESOLVE A execução não pode trazer transação de cartão da nossa referência (o valor foi " +
                "capturado: 422 `HELD_INTENT_PROOF_MISMATCH`), e toda order achada tem de estar cancelada, expirada " +
                "ou recusada, sem pagamento (senão 422 `HELD_INTENT_ORDER_NOT_FINAL`: cancele a order no terminal e " +
                "tente de novo). Efeito: a pendente vira `DECLINED` (ou `EXPIRED`, se nenhuma order foi achada); a " +
                "`AUTHORIZED` vira `RELEASED` e a captura pendente falha; a vencida (`EXPIRED`) não muda. Em todos, " +
                "a pré-autorização deixa de ser segura. $PROOF",
    )
    fun close(
        @PathVariable authorizationId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: CloseHeldCardAuthorizationRequest,
    ): HeldCardAuthorizationResolutionResponse =
        HeldCardAuthorizationResolutionResponse.of(
            held.close(
                CardAuthorizationId(authorizationId),
                request.reconciliationRunId,
                request.reason,
                approvalToken,
            ),
        )
}

@Schema(description = "A prova e o motivo da confirmação de uma pré-autorização segura.")
data class ConfirmHeldCardAuthorizationRequest(
    @field:Schema(description = "A execução da conciliação (pela porta do provedor) que cobre a pré-autorização.")
    val reconciliationRunId: UUID,
    @field:Schema(
        description = "Só na captura: o item da execução com a transação da captura (o pagamento e o valor).",
        nullable = true,
    )
    val reconciliationItemId: UUID? = null,
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "A prova e o motivo do encerramento de uma pré-autorização segura.")
data class CloseHeldCardAuthorizationRequest(
    @field:Schema(
        description = "A execução da conciliação (pela porta do provedor) que prova que nada foi capturado.",
    )
    val reconciliationRunId: UUID,
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "Uma pré-autorização Smart POS segura, à espera de resolução.")
data class HeldCardAuthorizationResponse(
    val authorizationId: UUID,
    val provider: String,
    @field:ExtensibleEnum
    @field:Schema(description = "Por que está segura: `MISMATCH`, `UNKNOWN_STATE` ou `ORDER_NOT_RECORDED`. $UNKNOWN")
    val holdReason: TerminalHoldReason,
    @field:ExtensibleEnum
    @field:Schema(description = "A situação gravada: `PENDING`, `AUTHORIZED` ou `EXPIRED`. $UNKNOWN")
    val status: CardAuthorizationStatus,
    val amount: Money,
    val createdAt: Instant,
    @field:Schema(description = "Há uma captura pendente (a intenção de captura ainda não confirmada).")
    val captureInProgress: Boolean,
    @field:Schema(description = "A liberação (o cancelamento da order) já foi pedida.")
    val releaseRequested: Boolean,
) {
    companion object {
        fun of(view: HeldCardAuthorizationView) =
            HeldCardAuthorizationResponse(
                view.authorizationId,
                view.provider.value,
                view.holdReason,
                view.status,
                view.amount,
                view.createdAt,
                view.captureInProgress,
                view.releaseRequested,
            )
    }
}

@Schema(description = "A resolução de uma pré-autorização segura.")
data class HeldCardAuthorizationResolutionResponse(
    val authorizationId: UUID,
    @field:ExtensibleEnum
    @field:Schema(description = "O que se decidiu: `CONFIRMED` ou `CLOSED`. $UNKNOWN")
    val action: HeldCardAuthorizationAction,
    @field:ExtensibleEnum
    @field:Schema(description = "O motivo pelo qual estava segura. $UNKNOWN")
    val holdReason: TerminalHoldReason,
    @field:ExtensibleEnum
    @field:Schema(description = "A situação da pré-autorização depois da resolução. $UNKNOWN")
    val status: CardAuthorizationStatus,
    val resolvedAt: Instant,
    @field:Schema(description = "Quem aprovou, se foi por token de superior.", nullable = true)
    val approvedBy: UUID?,
) {
    companion object {
        fun of(view: HeldCardAuthorizationResolutionView) =
            HeldCardAuthorizationResolutionResponse(
                view.authorizationId,
                view.action,
                view.holdReason,
                view.statusAfter,
                view.resolvedAt,
                view.approvedBy,
            )
    }
}
