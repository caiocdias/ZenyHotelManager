package com.zeny.hotel.payments.web

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationItemView
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResolutionView
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationRunView
import com.zeny.hotel.payments.application.ReconciliationRuns
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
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
import java.time.LocalDate
import java.util.UUID

private const val CODE_PATTERN = "^[A-Z][A-Z0-9_]{0,29}$"
private const val ACQUIRER_PATTERN = "^[A-Z0-9_]{1,30}$"
private const val FORMAT_PATTERN = "^[a-z][a-z0-9-]{0,31}$"
private const val STATEMENT_LIMIT = 1024 * 1024
private const val UNKNOWN = "A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar."
private const val PERMISSION = "Exige `payments.reconciliation.manage`."

/**
 * A conciliação de pagamentos (D9 da E05 do M7): a execução pela porta do provedor ou pelo extrato CSV, a lista e a
 * leitura das execuções e dos itens divergentes, e a resolução de uma divergência. Todos exigem
 * `payments.reconciliation.manage`. A execução não leva `Idempotency-Key`: ela só lê do provedor e grava um resultado
 * interno (repetir cria outra execução, sem efeito financeiro nem externo).
 */
@ApiV1Controller
@RequestMapping("/payments/reconciliations")
@Tag(name = "payments", description = "Provedores de pagamento integrados.")
class ReconciliationController(
    private val runs: ReconciliationRuns,
) {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        operationId = "runPaymentReconciliation",
        summary = "Conciliar um período lendo as transações pela porta do provedor",
        description =
            "$PERMISSION O período (`from` e `to`, datas locais inclusivas, até 31 dias) tem de estar fechado. " +
                "Provedor sem fonte de transações ou sem conexão: 422 `RECONCILIATION_SOURCE_UNAVAILABLE`; leitura " +
                "que falha ou estoura o prazo: 502 `RECONCILIATION_SOURCE_FAILED`, sem nada gravado; período " +
                "inválido ou janela não fechada: 400 `VALIDATION_FAILED`.",
    )
    fun run(
        @Valid @RequestBody request: RunReconciliationRequest,
    ): ReconciliationRunResponse =
        ReconciliationRunResponse.of(
            runs.runFromProvider(
                ReconciliationRequest(PaymentProviderCode(request.provider), null, request.from, request.to),
            ),
        )

    @PostMapping("/statements", consumes = ["text/csv"])
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        operationId = "runPaymentReconciliationFromStatement",
        requestBody =
            io.swagger.v3.oas.annotations.parameters.RequestBody(
                required = true,
                description = "O extrato CSV (até 1 MB e 5 000 linhas).",
                content = [Content(mediaType = "text/csv", schema = Schema(type = "string"))],
            ),
        summary = "Conciliar um período a partir de um extrato CSV",
        description =
            "$PERMISSION O corpo é o extrato `text/csv` (até 1 MB e 5 000 linhas), no formato nomeado em `format` " +
                "(`zeny.payments.reconciliation.statement-formats`). Extrato inválido, grande demais, de formato " +
                "desconhecido ou com célula que pareça número de cartão: 400 `RECONCILIATION_STATEMENT_INVALID` com " +
                "as linhas e os motivos (nunca o conteúdo de uma célula), sem nada gravado. No TEF o `acquirer` é " +
                "obrigatório; nos demais, não se informa.",
    )
    @Suppress("LongParameterList") // os parâmetros de consulta do extrato, mais o corpo
    fun runFromStatement(
        @Parameter(description = "Nome do formato de extrato configurado.")
        @RequestParam(defaultValue = "default")
        @Pattern(regexp = FORMAT_PATTERN) format: String,
        @Parameter(description = "Código do provedor.")
        @RequestParam
        @Pattern(regexp = CODE_PATTERN)
        @NoCardNumber provider: String,
        @Parameter(description = "O adquirente do extrato (obrigatório no TEF).")
        @RequestParam(required = false)
        @Pattern(regexp = ACQUIRER_PATTERN) acquirer: String?,
        @Parameter(description = "No TEF, também as vendas sem adquirente gravado.")
        @RequestParam(defaultValue = "false") includeUnassigned: Boolean,
        @RequestParam from: LocalDate,
        @RequestParam to: LocalDate,
        http: HttpServletRequest,
    ): ReconciliationRunResponse {
        runs.requireManage()
        // Lê no máximo 1 MB + 1 byte: o excesso é recusado pelo analisador sem ler o resto.
        val content = http.inputStream.readNBytes(STATEMENT_LIMIT + 1)
        val request =
            ReconciliationRequest(PaymentProviderCode(provider), acquirer, from, to, includeUnassigned, format)
        return ReconciliationRunResponse.of(runs.runFromStatement(request, content))
    }

    @GetMapping
    @Operation(
        operationId = "listPaymentReconciliations",
        summary = "Listar as execuções da conciliação",
        description = "$PERMISSION Paginação por cursor, da mais nova à mais antiga.",
    )
    fun list(
        @Valid page: PageParams,
    ): CursorPage<ReconciliationRunResponse> = runs.list(page).map(ReconciliationRunResponse::of)

    @GetMapping("/{runId}")
    @Operation(
        operationId = "getPaymentReconciliation",
        summary = "Ler o resumo de uma execução da conciliação",
        description = "$PERMISSION Inexistente: 404 `RECONCILIATION_NOT_FOUND`.",
    )
    fun get(
        @PathVariable runId: UUID,
    ): ReconciliationRunResponse = ReconciliationRunResponse.of(runs.get(runId))

    @GetMapping("/{runId}/items")
    @Operation(
        operationId = "listPaymentReconciliationItems",
        summary = "Listar os itens divergentes de uma execução",
        description =
            "$PERMISSION Só os itens que não casaram, com a resolução se a divergência já foi resolvida (também " +
                "por outra execução que a achou de novo). Paginação por cursor, do mais novo ao mais antigo.",
    )
    fun items(
        @PathVariable runId: UUID,
        @Valid page: PageParams,
    ): CursorPage<ReconciliationItemResponse> = runs.items(runId, page).map(ReconciliationItemResponse::of)

    @PostMapping("/items/{itemId}/resolution")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(
        operationId = "resolvePaymentReconciliationItem",
        summary = "Resolver uma divergência da conciliação com um motivo",
        description =
            "$PERMISSION É ciência com motivo, auditada: não altera intenção, venda, pedido nem pagamento. Item " +
                "casado: 422 `RECONCILIATION_ITEM_NOT_DIVERGENT`; inexistente: 404 `RECONCILIATION_NOT_FOUND`; " +
                "divergência já resolvida (inclusive a corrida de duas resoluções): 409 " +
                "`RECONCILIATION_DIVERGENCE_ALREADY_RESOLVED` (já resolvida; para quem repetiu o próprio pedido, " +
                "equivale a concluída).",
    )
    fun resolve(
        @PathVariable itemId: UUID,
        @Valid @RequestBody request: ResolveReconciliationRequest,
    ): ReconciliationResolutionResponse = ReconciliationResolutionResponse.of(runs.resolve(itemId, request.reason))
}

@Schema(description = "Pedido de conciliação de um período pela porta do provedor.")
data class RunReconciliationRequest(
    @field:Schema(description = "Código do provedor integrado.")
    @field:Pattern(regexp = CODE_PATTERN)
    @field:NoCardNumber
    val provider: String,
    @field:Schema(description = "Primeiro dia do período (data local do hotel, inclusivo).")
    val from: LocalDate,
    @field:Schema(description = "Último dia do período (data local do hotel, inclusivo; até 31 dias).")
    val to: LocalDate,
)

@Schema(description = "O motivo da resolução de uma divergência.")
data class ResolveReconciliationRequest(
    @field:Schema(description = "O motivo, de 3 a 500 caracteres; nunca um número de cartão.")
    @field:NotBlank
    @field:Size(min = 3, max = 500)
    @field:NoCardNumber
    val reason: String,
)

@Schema(description = "Uma execução da conciliação, com as contagens.")
data class ReconciliationRunResponse(
    val id: UUID,
    val provider: String,
    @field:Schema(description = "O adquirente (só no TEF).", nullable = true)
    val acquirer: String?,
    @field:ExtensibleEnum
    @field:Schema(description = "De onde vieram as transações: `PROVIDER` ou `STATEMENT`. $UNKNOWN")
    val source: ReconciliationSource,
    val from: LocalDate,
    val to: LocalDate,
    val windowStart: Instant,
    val windowEnd: Instant,
    @field:Schema(description = "Transações do provedor lidas (no escopo).")
    val transactionCount: Int,
    @field:Schema(description = "Linhas do extrato fora do escopo (filtro, valor não positivo).")
    val outOfScopeCount: Int,
    val matchedCount: Int,
    val divergenceCount: Int,
    val executedAt: Instant,
) {
    companion object {
        fun of(view: ReconciliationRunView) =
            ReconciliationRunResponse(
                id = view.id,
                provider = view.provider.value,
                acquirer = view.acquirer,
                source = view.source,
                from = view.from,
                to = view.to,
                windowStart = view.windowStart,
                windowEnd = view.windowEnd,
                transactionCount = view.transactionCount,
                outOfScopeCount = view.outOfScopeCount,
                matchedCount = view.matchedCount,
                divergenceCount = view.divergenceCount,
                executedAt = view.executedAt,
            )
    }
}

@Schema(description = "A resolução de uma divergência.")
data class ReconciliationResolutionResponse(
    val id: UUID,
    val itemId: UUID,
    val reason: String,
    val resolvedBy: UUID,
    val resolvedAt: Instant,
) {
    companion object {
        fun of(view: ReconciliationResolutionView) =
            ReconciliationResolutionResponse(view.id, view.itemId, view.reason, view.resolvedBy, view.resolvedAt)
    }
}

@Schema(description = "Um item divergente da conciliação; o lado que não existe vem nulo.")
data class ReconciliationItemResponse(
    val id: UUID,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "O tipo da divergência: `AMOUNT_MISMATCH`, `PAYMENT_WITHOUT_TRANSACTION`, " +
                "`TRANSACTION_WITHOUT_PAYMENT` ou `TEF_UNVERIFIED_UNMATCHED` (e `MATCHED`, que a lista não traz). " +
                UNKNOWN,
    )
    val result: ReconciliationResult,
    @field:Schema(description = "A chave estável da divergência (`v1:...`).", nullable = true)
    val divergenceKey: String?,
    @field:Schema(description = "A intenção de pagamento nossa, se houver.", nullable = true)
    val intentId: UUID?,
    @field:Schema(description = "A transação de cartão nossa, se houver.", nullable = true)
    val cardTransactionId: UUID?,
    @field:ExtensibleEnum
    @field:Schema(description = "`PIX` ou `CARD`. $UNKNOWN")
    val transactionKind: ProviderTransactionKind,
    @field:Schema(
        description = "A referência da transação no provedor (endToEndId, id do pagamento ou NSU).",
        nullable = true,
    )
    val providerReference: String?,
    @field:Schema(description = "A nossa referência que o provedor traz (txid, external_reference).", nullable = true)
    val providerOurReference: String?,
    @field:Schema(nullable = true)
    val providerAmount: Money?,
    @field:Schema(nullable = true)
    val providerOccurredAt: Instant?,
    @field:Schema(nullable = true)
    val recordedAmount: Money?,
    @field:Schema(nullable = true)
    val recordedAt: Instant?,
    @field:Schema(description = "A resolução, se a divergência já foi resolvida.", nullable = true)
    val resolution: ReconciliationResolutionResponse?,
) {
    companion object {
        fun of(view: ReconciliationItemView) =
            ReconciliationItemResponse(
                id = view.id,
                result = view.result,
                divergenceKey = view.divergenceKey,
                intentId = view.intentId,
                cardTransactionId = view.cardTransactionId,
                transactionKind = view.transactionKind,
                providerReference = view.providerReference,
                providerOurReference = view.providerOurReference,
                providerAmount = view.providerAmount,
                providerOccurredAt = view.providerOccurredAt,
                recordedAmount = view.recordedAmount,
                recordedAt = view.recordedAt,
                resolution = view.resolution?.let(ReconciliationResolutionResponse::of),
            )
    }
}
