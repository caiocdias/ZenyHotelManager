package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.PaymentId
import com.zeny.hotel.billing.RefundRequestId
import com.zeny.hotel.billing.RefundRequestState
import com.zeny.hotel.billing.application.RefundRequestSending
import com.zeny.hotel.billing.application.RefundRequestService
import com.zeny.hotel.shared.APPROVAL_TOKEN_HEADER
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.Idempotent
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.net.URI
import java.util.UUID

/**
 * Pedidos de reembolso integrado na conta (E17 do M7): pedir a devolução de um recebimento que entrou pelo provedor
 * (Pix, cartão Smart POS ou cartão TEF; o cartão é só total) e ler o pedido com a situação da devolução. No cartão TEF
 * (E25 do M7) o terminal estorna e o cliente reporta o resultado em `card-result`. Pedir é ação **sensível** (a do
 * reembolso manual: step-up por aprovação de superior, RN-12) e exige o turno de caixa aberto do próprio usuário;
 * ler, `billing.folios.read`. O
 * `POST` exige `Idempotency-Key`. O pedido grava e pede a devolução numa transação ([RefundRequestService]) e só
 * depois, fora de transação, a envia ao provedor ([RefundRequestSending]).
 */
@ApiV1Controller
@RequestMapping("/folios/{folioId}/refund-requests")
@Tag(name = BILLING_TAG, description = BILLING_TAG_DESCRIPTION)
class RefundRequestsController(
    private val refunds: RefundRequestService,
    private val sending: RefundRequestSending,
) {
    @PostMapping
    @Idempotent
    @Operation(
        operationId = "requestRefund",
        summary = "Pedir o reembolso de um recebimento pelo provedor",
        description =
            "Pede ao provedor a devolução de um recebimento que entrou por ele (Pix, cartão Smart POS ou cartão " +
                "TEF), no turno " +
                "de caixa aberto do próprio usuário (sem turno: 422 `CASHIER_SHIFT_REQUIRED`). **Nenhum reembolso " +
                "nasce agora**: a linha de reembolso só é registrada depois, quando o provedor confirma a devolução. " +
                "Se o provedor estiver fora do ar, a resposta é 201 com `provider.sending` `PENDING`: o envio é " +
                "repetido depois. **Cartão TEF** (E25): não há provedor a chamar; a resposta é 201 com " +
                "`provider.sending` `CLIENT_REPORT` e `provider.expiresAt` (o prazo do reporte): faça o estorno no " +
                "terminal e reporte o " +
                "resultado em `POST …/refund-requests/{id}/card-result` **antes do prazo**; sem reporte, o estorno é " +
                "recusado (`FAILED`, `TEF_REFUND_EXPIRED`) e o valor volta ao reembolsável. O terminal e o NSU da " +
                "venda original estão no `card` do recebimento original. Exige antes `billing.folios.read`. " +
                "Recebimento inexistente ou de outra conta: 400 " +
                "`UNKNOWN_PAYMENT` (campo `paymentId`); que não entrou por um provedor integrado: 422 " +
                "`REFUND_REQUEST_NOT_INTEGRATED` (use o reembolso manual); reembolso de um reembolso: 422 " +
                "`PAYMENT_NOT_REFUNDABLE`; o estorno de cartão (Smart POS ou TEF) é só total (valor diferente do " +
                "recebimento, ou recebimento com reembolso registrado ou em andamento): 422 " +
                "`REFUND_PARTIAL_NOT_SUPPORTED`; acima do reembolsável (o pago menos os reembolsos registrados e os " +
                "pedidos em andamento): 422 `REFUND_EXCEEDS_REFUNDABLE`; conta encerrada: 409 `FOLIO_CLOSED`; sem " +
                "provedor ligado: 422 `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`. Essas regras vêm antes da " +
                "aprovação. Ação **sensível** com o limite `maxAmount` sobre o total reembolsado e em andamento do " +
                "recebimento: sem `billing.payments.refund`, ou acima do limite, 403 `APPROVAL_REQUIRED` (com " +
                "`action`, `permission`, `resourceRef` e `limit`); repita com o `X-Approval-Token` de " +
                "`POST /api/v1/auth/approvals` e **outra** `Idempotency-Key`.",
    )
    @ApiResponse(
        responseCode = "201",
        description = "Pedido criado; a devolução está pedida ao provedor (no cartão TEF, à espera do reporte).",
    )
    fun request(
        @PathVariable folioId: UUID,
        @RequestHeader(APPROVAL_TOKEN_HEADER, required = false) approvalToken: String?,
        @Valid @RequestBody request: RequestRefundRequest,
    ): ResponseEntity<RefundRequestResponse> {
        val requested =
            refunds.request(
                FolioId(folioId),
                PaymentId(checkNotNull(request.paymentId)),
                checkNotNull(request.amount),
                request.reason,
                approvalToken,
            )
        // Fora de transação (a do `request` já retornou): o envio nunca vira 500 nem solta a Idempotency-Key.
        val view = sending.send(requested.id, requested)
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("/api/v1/folios/${view.folioId}/refund-requests/${view.id}"))
            .body(RefundRequestResponse.of(view))
    }

    @GetMapping
    @Operation(
        operationId = "listRefundRequests",
        summary = "Listar os pedidos de reembolso de uma conta",
        description =
            "Em ordem de registro, com a situação da devolução de cada um. `status` filtra pela situação. Exige " +
                "`billing.folios.read`. Conta inexistente: 404 `FOLIO_NOT_FOUND`; `status` desconhecido: 400 " +
                "`VALIDATION_FAILED`; cursor ilegível: 400 `INVALID_CURSOR`.",
    )
    fun list(
        @PathVariable folioId: UUID,
        @Parameter(description = "Só os pedidos nesta situação.")
        @RequestParam(required = false) status: RefundRequestState?,
        @Valid page: PageParams,
    ): CursorPage<RefundRequestResponse> = refunds.list(FolioId(folioId), status, page).map(RefundRequestResponse::of)

    @GetMapping("/{refundRequestId}")
    @Operation(
        operationId = "getRefundRequest",
        summary = "Consultar um pedido de reembolso",
        description =
            "O pedido com a situação da devolução no provedor. Exige `billing.folios.read`. Inexistente nesta conta: " +
                "404 `REFUND_REQUEST_NOT_FOUND`.",
    )
    fun get(
        @PathVariable folioId: UUID,
        @PathVariable refundRequestId: UUID,
    ): RefundRequestResponse = RefundRequestResponse.of(refunds.get(FolioId(folioId), RefundRequestId(refundRequestId)))

    @PostMapping("/{refundRequestId}/allocate")
    @Idempotent
    @Operation(
        operationId = "allocateRefundRequest",
        summary = "Alocar um reembolso a alocar no próprio turno",
        description =
            "Registra na conta a linha de reembolso de um pedido `UNALLOCATED` (a devolução foi confirmada quando " +
                "quem pediu não tinha turno de caixa aberto, ou com a conta encerrada), no turno de caixa aberto e " +
                "em nome de quem aloca, com a data operacional corrente; o pedido fica `RECORDED`. Sem corpo e sem " +
                "nova aprovação: vale a do pedido. Exige `billing.payments.refund`. Sem turno aberto: 422 " +
                "`CASHIER_SHIFT_REQUIRED`; pedido que não está `UNALLOCATED`: 409 " +
                "`REFUND_REQUEST_NOT_UNALLOCATED`; conta encerrada: 409 `FOLIO_CLOSED` (reabra antes); inexistente " +
                "nesta conta: 404 `REFUND_REQUEST_NOT_FOUND`.",
    )
    @ApiResponse(responseCode = "200", description = "Reembolso registrado; o pedido está `RECORDED`.")
    fun allocate(
        @PathVariable folioId: UUID,
        @PathVariable refundRequestId: UUID,
    ): RefundRequestResponse =
        RefundRequestResponse.of(refunds.allocate(FolioId(folioId), RefundRequestId(refundRequestId)))

    @PostMapping("/{refundRequestId}/card-result")
    @Idempotent
    @Operation(
        operationId = "reportRefundCardResult",
        summary = "Reportar o resultado de um estorno de cartão no terminal TEF",
        description =
            "**Contrato de duas fases**, o da venda (`reportCardResult`): o cliente só confirma o estorno no " +
                "terminal depois de a resposta dizer que ele foi gravado. Decida pelo `outcome` e pelo `code`, nunca " +
                "só pelo status HTTP. O `nsu` é o NSU **do estorno** no terminal, não o da venda (um terminal e um " +
                "NSU são uma operação só: o NSU da venda dá `409 CARD_REPORT_CONFLICT`); o terminal e o NSU da " +
                "venda original estão no `card` do recebimento original. `200 RECORDED`: o estorno foi gravado e o " +
                "reembolso será registrado na conta pela regra do turno: confirme no terminal. `200 DISCREPANCY`: " +
                "aprovado depois de o estorno já estar vencido ou final (ou por outro NSU), gravado para a " +
                "conciliação, sem reembolso: desfaça o estorno no terminal se ainda puder. `200 DECLINED`: recusa, " +
                "nada a confirmar; o pedido fica `FAILED` e o valor volta ao reembolsável (um novo estorno é um " +
                "pedido novo, com nova aprovação). `422 CARD_AMOUNT_MISMATCH`, `400 VALIDATION_FAILED`, `400 " +
                "PAYMENT_INTENT_INVALID` e `400 CARD_NUMBER_NOT_ACCEPTED`: nada foi gravado, desfaça o estorno. " +
                "`409 CARD_REPORT_CONFLICT`: o terminal e o NSU já estão gravados com outros dados ou para outra " +
                "operação: **não desfaça**, repita o reporte original ou escale. `409 CONCURRENT_UPDATE`: repita o " +
                "mesmo reporte (a mesma `Idempotency-Key` serve). `5xx` e timeout: repita o mesmo reporte com uma " +
                "`Idempotency-Key` nova (o `5xx` fica guardado sob a chave; o NSU e o terminal tornam a repetição " +
                "segura). `403`: não confirme; peça a um operador com `billing.payments.refund` que repita o mesmo " +
                "reporte, ou escale (o estorno pode já estar gravado). `404`: o pedido não é desta conta: desfaça o " +
                "estorno. `409 REFUND_REQUEST_NOT_TEF` (o pedido é de Pix ou de cartão Smart POS, confirmados pelo " +
                "provedor: nada foi reportado): não confirme e escale. Repetir o mesmo reporte, mesmo com o pedido " +
                "já registrado, devolve o mesmo `outcome`. Qualquer outro código, ou um `outcome` desconhecido: não " +
                "confirme; repita o mesmo reporte ou escale. Exige `billing.folios.read` e `billing.payments.refund` " +
                "**ou** ser quem pediu este estorno (a aprovação do pedido já cobriu a ação, sem nova aprovação); a " +
                "trilha do `payments` registra quem reportou. Não depende de a conta estar aberta nem de haver " +
                "turno: o reembolso aprovado fica " +
                "\"a alocar\" se preciso. **Nunca** envie o número do cartão nem o CVV.",
    )
    @ApiResponse(responseCode = "200", description = "O reporte foi aplicado: veja o `outcome`.")
    fun cardResult(
        @PathVariable folioId: UUID,
        @PathVariable refundRequestId: UUID,
        @Valid @RequestBody body: CardResultRequest,
    ): CardResultResponse =
        CardResultResponse(
            refunds.reportCardResult(FolioId(folioId), RefundRequestId(refundRequestId), body.toReport()),
        )
}
