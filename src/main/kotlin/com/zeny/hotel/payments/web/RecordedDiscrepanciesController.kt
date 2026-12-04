package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.RecordedDiscrepancies
import com.zeny.hotel.payments.application.RecordedDiscrepancyLink
import com.zeny.hotel.payments.application.RecordedDiscrepancyResolutionView
import com.zeny.hotel.payments.application.RecordedDiscrepancySource
import com.zeny.hotel.payments.application.RecordedDiscrepancyView
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import java.time.Instant
import java.util.UUID

private const val UNKNOWN_VALUE = "A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar."
private const val MANAGE = "Exige `payments.reconciliation.manage`."

/**
 * As divergências gravadas desde a E01 (E31 do M7): a lista e a leitura, com o item da conciliação que as cobre, e a
 * resolução (ciência com motivo, auditada). Sem `Idempotency-Key`: a resolução não tem efeito financeiro nem externo e
 * a repetição é `409`, como a da conciliação (E05).
 */
@ApiV1Controller
@RequestMapping("/payments/recorded-discrepancies")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class RecordedDiscrepanciesController(
    private val discrepancies: RecordedDiscrepancies,
) {
    @GetMapping
    @Operation(
        operationId = "listRecordedPaymentDiscrepancies",
        summary = "Listar as divergências gravadas, com o item da conciliação e a resolução",
        description =
            "$MANAGE As divergências que o servidor gravou ao receber do provedor ou do terminal uma observação que " +
                "não casou (confirmação, pré-autorização ou liberação, estorno TEF), da mais nova à mais antiga, por " +
                "cursor. `resolved` filtra as resolvidas (`true`) ou as abertas (`false`); sem ele, todas.",
    )
    fun list(
        @Parameter(description = "Só as resolvidas (`true`) ou só as abertas (`false`).")
        @RequestParam(required = false) resolved: Boolean?,
        @Valid page: PageParams,
    ): CursorPage<RecordedDiscrepancyResponse> = discrepancies.list(resolved, page).map(RecordedDiscrepancyResponse::of)

    @GetMapping("/{source}/{id}")
    @Operation(
        operationId = "getRecordedPaymentDiscrepancy",
        summary = "Ler uma divergência gravada",
        description = "$MANAGE Inexistente: 404 `RECORDED_DISCREPANCY_NOT_FOUND`.",
    )
    fun get(
        @PathVariable source: RecordedDiscrepancySource,
        @PathVariable id: UUID,
    ): RecordedDiscrepancyResponse = RecordedDiscrepancyResponse.of(discrepancies.get(source, id))

    @PostMapping("/{source}/{id}/resolution")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        operationId = "resolveRecordedPaymentDiscrepancy",
        summary = "Resolver uma divergência gravada com um motivo",
        description =
            "$MANAGE É ciência com motivo, auditada, ligada ao item da conciliação que cobre a divergência (o mais " +
                "recente): não altera a divergência, a intenção, a venda nem a devolução. Sem execução da " +
                "conciliação que a cubra: 422 `RECORDED_DISCREPANCY_NOT_RECONCILED`; inexistente: 404 " +
                "`RECORDED_DISCREPANCY_NOT_FOUND`; já resolvida (inclusive a corrida de duas resoluções): 409 " +
                "`RECORDED_DISCREPANCY_ALREADY_RESOLVED` (para quem repetiu o próprio pedido, equivale a " +
                "concluída).",
    )
    fun resolve(
        @PathVariable source: RecordedDiscrepancySource,
        @PathVariable id: UUID,
        @Valid @RequestBody request: ResolveRecordedDiscrepancyRequest,
    ): RecordedDiscrepancyResponse = RecordedDiscrepancyResponse.of(discrepancies.resolve(source, id, request.reason))
}

@Schema(description = "O motivo da resolução de uma divergência gravada.")
data class ResolveRecordedDiscrepancyRequest(
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "O item da conciliação que cobre a divergência (o da execução mais recente que a trouxe).")
data class RecordedDiscrepancyLinkResponse(
    val runId: UUID,
    val itemId: UUID,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "O resultado do item: `MATCHED`, `AMOUNT_MISMATCH`, `PAYMENT_WITHOUT_TRANSACTION`, " +
                "`TRANSACTION_WITHOUT_PAYMENT` ou `TEF_UNVERIFIED_UNMATCHED`. $UNKNOWN_VALUE",
    )
    val result: ReconciliationResult,
    val executedAt: Instant,
) {
    companion object {
        fun of(link: RecordedDiscrepancyLink) =
            RecordedDiscrepancyLinkResponse(link.runId, link.itemId, link.result, link.executedAt)
    }
}

@Schema(description = "A resolução de uma divergência gravada.")
data class RecordedDiscrepancyResolutionResponse(
    val id: UUID,
    @field:Schema(description = "O item da conciliação que cobria a divergência quando ela foi resolvida.")
    val reconciliationItemId: UUID,
    val reason: String,
    val resolvedBy: UUID,
    val resolvedAt: Instant,
) {
    companion object {
        fun of(view: RecordedDiscrepancyResolutionView) =
            RecordedDiscrepancyResolutionResponse(
                view.id,
                view.reconciliationItemId,
                view.reason,
                view.resolvedBy,
                view.resolvedAt,
            )
    }
}

@Schema(description = "Uma divergência gravada; os ids que a fonte não tem vêm nulos.")
data class RecordedDiscrepancyResponse(
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "De onde vem: `CONFIRMATION` (observação do provedor que não casou com a intenção), " +
                "`CARD_AUTHORIZATION_REPORT` (reporte de pré-autorização ou liberação) ou `TEF_REFUND_REPORT` " +
                "(reporte de estorno TEF). $UNKNOWN_VALUE",
    )
    val source: RecordedDiscrepancySource,
    val id: UUID,
    @field:Schema(
        description =
            "O tipo: em `CONFIRMATION`, o da divergência (`AMOUNT_MISMATCH`, `PAID_AFTER_EXPIRY`, " +
                "`PAID_AFTER_FAILURE`, `DIFFERENT_END_TO_END_ID`, `DUPLICATE_END_TO_END_ID`, " +
                "`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`, `CARD_APPROVED_AFTER_FINAL`, " +
                "`FAILED_AFTER_SUCCESS`, `CARD_APPROVED_AFTER_DECLINE`); nos reportes, " +
                "`PRE_AUTHORIZATION`, `RELEASE` ou `REFUND`. $UNKNOWN_VALUE",
    )
    val kind: String,
    @field:Schema(nullable = true)
    val intentId: UUID?,
    @field:Schema(nullable = true)
    val refundId: UUID?,
    @field:Schema(nullable = true)
    val cardTransactionId: UUID?,
    @field:Schema(nullable = true)
    val cardAuthorizationId: UUID?,
    @field:Schema(description = "O valor observado.")
    val amount: Money,
    @field:Schema(description = "Quando o servidor recebeu a observação.")
    val observedAt: Instant,
    @field:Schema(
        description = "O item da conciliação que a cobre; nulo se nenhuma execução a trouxe.",
        nullable = true,
    )
    val reconciliation: RecordedDiscrepancyLinkResponse?,
    @field:Schema(description = "A resolução, se já foi resolvida.", nullable = true)
    val resolution: RecordedDiscrepancyResolutionResponse?,
) {
    companion object {
        fun of(view: RecordedDiscrepancyView) =
            RecordedDiscrepancyResponse(
                source = view.source,
                id = view.id,
                kind = view.kind,
                intentId = view.intentId,
                refundId = view.refundId,
                cardTransactionId = view.cardTransactionId,
                cardAuthorizationId = view.cardAuthorizationId,
                amount = view.amount,
                observedAt = view.observedAt,
                reconciliation = view.reconciliation?.let(RecordedDiscrepancyLinkResponse::of),
                resolution = view.resolution?.let(RecordedDiscrepancyResolutionResponse::of),
            )
    }
}
