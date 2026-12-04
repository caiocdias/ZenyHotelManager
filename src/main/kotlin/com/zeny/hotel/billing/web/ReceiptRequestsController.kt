package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.ReceiptRequestId
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.application.ReceiptRequestCharges
import com.zeny.hotel.billing.application.ReceiptRequestService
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
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.net.URI
import java.util.UUID

/**
 * Pedidos de recebimento na conta (E15, E03 e E22 do M7): pedir a cobrança Pix ou o cartão (TEF ou Smart POS) pela
 * recepção, ler o pedido com a cobrança e alocar o pagamento "a alocar". Pedir e alocar exigem
 * `billing.payments.receive` e o turno de caixa aberto do próprio usuário; ler, `billing.folios.read`. Os `POST` exigem
 * `Idempotency-Key`. O pedido grava e inicia a cobrança numa transação ([ReceiptRequestService]) e só depois, fora de
 * transação, envia a cobrança ao provedor ([ReceiptRequestCharges]).
 */
@ApiV1Controller
@RequestMapping("/folios/{folioId}/receipt-requests")
@Tag(name = BILLING_TAG, description = BILLING_TAG_DESCRIPTION)
class ReceiptRequestsController(
    private val receipts: ReceiptRequestService,
    private val charges: ReceiptRequestCharges,
) {
    @PostMapping
    @Idempotent
    @Operation(
        operationId = "requestReceipt",
        summary = "Pedir um recebimento Pix ou por cartão na conta",
        description =
            "No `PIX`, cria a cobrança no provedor (`txid`, copia e cola, validade); em `CREDIT_CARD` ou " +
                "`DEBIT_CARD`, com `card: {mode: TEF}`, cria a intenção no terminal do hotel (sem cobrança a enviar: " +
                "o terminal passa a venda e o cliente a reporta em `card-result`); com `card: {mode: SMART_POS, " +
                "terminal}`, cria a intenção no provedor de cartão e envia a order ao terminal escolhido (um dos " +
                "apelidos de `GET /card-terminals`): a venda é confirmada pela consulta ao provedor (pelo webhook do " +
                "terminal ou pelo job), nunca pelo cliente. O pedido de recebimento nasce no turno de " +
                "caixa aberto do próprio usuário (sem turno: 422 `CASHIER_SHIFT_REQUIRED`). **Nenhum pagamento " +
                "nasce agora**: o pagamento só existe confirmado, registrado depois pelo servidor. Se o provedor " +
                "estiver fora do ar, a resposta é 201 com o envio pendente (`pix.requestStatus` ou, no Smart POS, " +
                "`card.requestStatus` `PENDING`, e sem `copyAndPaste`): o envio é repetido depois e a leitura " +
                "(`GET`) mostra o copia e cola ou o envio. `deposit` marca o sinal. Exige " +
                "`billing.payments.receive`. Conta inexistente: 404 `FOLIO_NOT_FOUND`; encerrada: 409 " +
                "`FOLIO_CLOSED`; outra forma, ou `card` fora do cartão ou ausente nele: 422 " +
                "`RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`; sem provedor Pix ligado: 422 `PAYMENT_PIX_NOT_CONFIGURED`; " +
                "cartão TEF desligado: 422 `PAYMENT_TEF_NOT_ENABLED`; sem provedor de cartão com conexão no Smart " +
                "POS: 422 `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; `card.terminal` ausente no `SMART_POS` ou presente " +
                "no `TEF`: 400 `VALIDATION_FAILED` no campo; apelido não configurado: 400 `CARD_TERMINAL_UNKNOWN` " +
                "em `card.terminal`; validade do cartão fora de 1 a 60 minutos: 400 " +
                "`PAYMENT_INTENT_INVALID`; valor fora de 0,01 a 1.000.000,00: 400 `PAYMENT_INVALID`.",
    )
    @ApiResponse(
        responseCode = "201",
        description = "Pedido criado; a cobrança Pix ou a intenção do cartão está pendente.",
    )
    fun request(
        @PathVariable folioId: UUID,
        @Valid @RequestBody request: RequestReceiptRequest,
    ): ResponseEntity<ReceiptRequestResponse> {
        val requested =
            receipts.request(
                FolioId(folioId),
                checkNotNull(request.method).name,
                checkNotNull(request.amount),
                request.deposit,
                request.expiresInMinutes,
                request.card?.mode,
                request.card?.terminal,
            )
        // Fora de transação (a do `request` já retornou): o envio nunca vira 500 nem solta a Idempotency-Key.
        val view = charges.send(requested.id, requested)
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("/api/v1/folios/${view.folioId}/receipt-requests/${view.id}"))
            .body(ReceiptRequestResponse.of(view))
    }

    @GetMapping
    @Operation(
        operationId = "listReceiptRequests",
        summary = "Listar os pedidos de recebimento de uma conta",
        description =
            "Em ordem de registro, com a cobrança de cada um. `status` filtra pela situação (a lista `UNALLOCATED` é " +
                "o que chegou e espera a alocação). Exige `billing.folios.read`. Conta inexistente: 404 " +
                "`FOLIO_NOT_FOUND`; `status` desconhecido: 400 `VALIDATION_FAILED`; cursor ilegível: 400 " +
                "`INVALID_CURSOR`.",
    )
    fun list(
        @PathVariable folioId: UUID,
        @Parameter(description = "Só os pedidos nesta situação.")
        @RequestParam(required = false) status: ReceiptRequestStatus?,
        @Valid page: PageParams,
    ): CursorPage<ReceiptRequestResponse> =
        receipts.list(FolioId(folioId), status, page).map(ReceiptRequestResponse::of)

    @GetMapping("/{receiptRequestId}")
    @Operation(
        operationId = "getReceiptRequest",
        summary = "Consultar um pedido de recebimento",
        description =
            "O pedido com a cobrança Pix ou o cartão. O `copyAndPaste` só vem com a cobrança `PENDING` e não " +
                "segurada por divergência (`held`). No cartão, `card.chargeStatus` diz a situação da cobrança (a " +
                "recusa ou o vencimento no terminal deixam o pedido `AWAITING_PAYMENT`), e no Smart POS " +
                "`card.requestStatus` e `card.held` dizem o envio da order e se a intenção está segura à espera da " +
                "conciliação (nulos no pedido de uma captura de caução integrada, cujo modo `card.mode` vem da " +
                "intenção: o envio e a retenção aparecem no pedido de caução). " +
                "No Smart POS, com `EXPIRED` sem `held`, se a order chegou ao terminal o servidor pediu " +
                "o cancelamento dela; uma aprovação que ainda aconteça vira divergência e vai à conciliação (E05), " +
                "e vale conferir no terminal antes de cobrar de novo. O `chargeStatus` de um pagamento registrado " +
                "é a situação da cobrança e fica `SUCCEEDED` mesmo depois de um estorno. " +
                "Exige `billing.folios.read`. Inexistente nesta conta: 404 `RECEIPT_REQUEST_NOT_FOUND`.",
    )
    fun get(
        @PathVariable folioId: UUID,
        @PathVariable receiptRequestId: UUID,
    ): ReceiptRequestResponse =
        ReceiptRequestResponse.of(receipts.get(FolioId(folioId), ReceiptRequestId(receiptRequestId)))

    @PostMapping("/{receiptRequestId}/allocate")
    @Idempotent
    @Operation(
        operationId = "allocateReceiptRequest",
        summary = "Alocar um recebimento a alocar no próprio turno",
        description =
            "Registra na conta o pagamento de um pedido `UNALLOCATED` (o pagamento chegou quando quem pediu não " +
                "tinha turno de caixa aberto, ou com a conta encerrada), no turno de caixa aberto e em nome de quem " +
                "aloca, com a data operacional corrente; o pedido fica `RECORDED`. Sem corpo. Exige " +
                "`billing.payments.receive`. Sem turno aberto: 422 `CASHIER_SHIFT_REQUIRED`; pedido que não está " +
                "`UNALLOCATED`: 409 `RECEIPT_REQUEST_NOT_UNALLOCATED`; conta encerrada: 409 `FOLIO_CLOSED` (reabra " +
                "antes); inexistente nesta conta: 404 `RECEIPT_REQUEST_NOT_FOUND`.",
    )
    @ApiResponse(responseCode = "200", description = "Pagamento registrado; o pedido está `RECORDED`.")
    fun allocate(
        @PathVariable folioId: UUID,
        @PathVariable receiptRequestId: UUID,
    ): ReceiptRequestResponse =
        ReceiptRequestResponse.of(receipts.allocate(FolioId(folioId), ReceiptRequestId(receiptRequestId)))

    @PostMapping("/{receiptRequestId}/card-result")
    @Idempotent
    @Operation(
        operationId = "reportCardResult",
        summary = "Reportar o resultado de uma venda de cartão no terminal TEF",
        description =
            "**Contrato de duas fases**: o cliente só confirma a venda no terminal depois de a resposta dizer que " +
                "ela " +
                "foi gravada. Decida pelo `outcome` e pelo `code`, nunca só pelo status HTTP. `200 RECORDED`: a " +
                "venda " +
                "foi gravada e o pagamento será registrado na conta pela regra do turno: confirme no terminal. " +
                "`200 DISCREPANCY`: aprovada depois de a cobrança já estar vencida ou final (também o aprovado " +
                "do mesmo terminal e NSU já reportados como recusa neste pedido), gravada para a " +
                "conciliação, sem pagamento: desfaça a venda no terminal se ainda puder. `200 DECLINED`: recusa, " +
                "nada " +
                "a confirmar. `422 CARD_AMOUNT_MISMATCH`, `400 VALIDATION_FAILED`, `400 PAYMENT_INTENT_INVALID` e " +
                "`400 CARD_NUMBER_NOT_ACCEPTED`: nada foi gravado, desfaça a venda. `409 CARD_REPORT_CONFLICT`: o " +
                "terminal e o NSU já estão gravados com outros dados ou para outro pedido: **não desfaça**, repita o " +
                "reporte original ou escale. `409 CONCURRENT_UPDATE`: repita o mesmo reporte (a mesma " +
                "`Idempotency-Key` serve). `5xx` e timeout: repita o mesmo reporte com uma `Idempotency-Key` nova (o " +
                "`5xx` fica guardado sob a chave; o NSU e o terminal tornam a repetição segura). `403`: não " +
                "confirme; " +
                "peça a um operador com `billing.payments.receive` que repita o mesmo reporte, ou escale (a venda " +
                "pode já estar gravada). `404`: o pedido não é desta conta: desfaça a venda. " +
                "`409 RECEIPT_REQUEST_NOT_CARD` (o pedido não é de cartão) e `409 RECEIPT_REQUEST_NOT_TEF` (o pedido " +
                "é do Smart POS, inclusive a captura de uma caução, confirmado pela consulta ao provedor: nada foi " +
                "reportado): não confirme e escale. Este endpoint também reporta a captura TEF de uma caução " +
                "integrada (o pedido devolvido por `POST /folios/{folioId}/card-authorization-requests/{id}/" +
                "capture`). " +
                "Repetir o mesmo " +
                "reporte, mesmo com o pedido já registrado, devolve o mesmo `outcome`. Qualquer outro " +
                "código, ou um `outcome` desconhecido: não confirme; repita o mesmo reporte ou escale. Exige " +
                "`billing.payments.receive` (qualquer operador com a permissão reporta; a trilha registra quem). Não " +
                "depende de a conta estar aberta nem de haver turno: o pagamento aprovado fica \"a alocar\" se " +
                "preciso. **Nunca** envie o número do cartão nem o CVV.",
    )
    @ApiResponse(responseCode = "200", description = "O reporte foi aplicado: veja o `outcome`.")
    fun cardResult(
        @PathVariable folioId: UUID,
        @PathVariable receiptRequestId: UUID,
        @Valid @RequestBody body: CardResultRequest,
    ): CardResultResponse =
        CardResultResponse(
            receipts.reportCardResult(FolioId(folioId), ReceiptRequestId(receiptRequestId), body.toReport()),
        )
}
