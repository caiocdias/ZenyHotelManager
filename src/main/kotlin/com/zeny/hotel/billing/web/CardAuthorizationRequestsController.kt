package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.application.CardAuthorizationRequestSending
import com.zeny.hotel.billing.application.CardAuthorizationRequestService
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.Idempotent
import com.zeny.hotel.shared.PageParams
import io.swagger.v3.oas.annotations.Operation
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
import java.net.URI
import java.util.UUID

/**
 * Pedidos de caução por cartão integrada na conta (E04 do M7): pedir a pré-autorização (TEF ou Smart POS) e ler a lista
 * e cada pedido com a situação do `payments`. Pedir exige `billing.payments.receive` e `Idempotency-Key`; ler,
 * `billing.folios.read`. O pedido grava e inicia a pré-autorização numa transação ([CardAuthorizationRequestService]) e
 * só depois, fora de transação, envia a order ao terminal ([CardAuthorizationRequestSending]).
 */
@ApiV1Controller
@RequestMapping("/folios/{folioId}/card-authorization-requests")
@Tag(name = BILLING_TAG, description = BILLING_TAG_DESCRIPTION)
class CardAuthorizationRequestsController(
    private val requests: CardAuthorizationRequestService,
    private val sending: CardAuthorizationRequestSending,
) {
    @PostMapping
    @Idempotent
    @Operation(
        operationId = "requestCardAuthorization",
        summary = "Pedir uma caução por cartão integrada na conta",
        description =
            "Cria a pré-autorização no `payments`: com `card: {mode: TEF}`, o terminal do hotel passa a " +
                "pré-autorização e o cliente a reporta; com `card: {mode: SMART_POS, terminal}`, o servidor envia a " +
                "order ao terminal escolhido (um dos apelidos de `GET /card-terminals`) e a aprovação vem da " +
                "consulta ao provedor, nunca do cliente. **Não exige turno de caixa** (como a caução manual) e não " +
                "muda o saldo da conta: o valor só entra no saldo quando capturado. Se o provedor estiver fora do " +
                "ar, a resposta é 201 com `requestStatus` `PENDING` (o envio é repetido depois). Exige " +
                "`billing.payments.receive`. Conta inexistente: 404 `FOLIO_NOT_FOUND`; encerrada: 409 " +
                "`FOLIO_CLOSED`; `card.terminal` ausente no `SMART_POS` ou presente no `TEF`: 400 " +
                "`VALIDATION_FAILED` no campo; apelido não configurado: 400 `CARD_TERMINAL_UNKNOWN` em " +
                "`card.terminal`; TEF desligado: 422 `PAYMENT_TEF_NOT_ENABLED`; sem provedor de cartão com conexão " +
                "no Smart POS: 422 `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; janela fora de 1 a 60 minutos: 400 " +
                "`VALIDATION_FAILED`; valor fora de 0,01 a 1.000.000,00: 400 `PAYMENT_INVALID`.",
    )
    @ApiResponse(responseCode = "201", description = "Pedido criado; a pré-autorização está `PENDING`.")
    fun request(
        @PathVariable folioId: UUID,
        @Valid @RequestBody request: RequestCardAuthorizationRequest,
    ): ResponseEntity<CardAuthorizationRequestResponse> {
        val card = checkNotNull(request.card)
        val requested =
            requests.request(
                FolioId(folioId),
                checkNotNull(request.amount),
                checkNotNull(card.mode),
                card.terminal,
                request.expiresInMinutes,
            )
        // Fora de transação (a do `request` já retornou): o envio nunca vira 500 nem solta a Idempotency-Key.
        val view = sending.sendAuthorization(requested)
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .location(URI.create("/api/v1/folios/${view.folioId}/card-authorization-requests/${view.id}"))
            .body(CardAuthorizationRequestResponse.of(view))
    }

    @GetMapping
    @Operation(
        operationId = "listCardAuthorizationRequests",
        summary = "Listar os pedidos de caução integrada de uma conta",
        description =
            "Em ordem de registro, paginada por cursor, com a situação lida do `payments`. Exige " +
                "`billing.folios.read`. Conta inexistente: 404 `FOLIO_NOT_FOUND`; cursor ilegível: 400 " +
                "`INVALID_CURSOR`.",
    )
    fun list(
        @PathVariable folioId: UUID,
        @Valid page: PageParams,
    ): CursorPage<CardAuthorizationRequestResponse> =
        requests.list(FolioId(folioId), page).map(CardAuthorizationRequestResponse::of)

    @GetMapping("/{id}")
    @Operation(
        operationId = "getCardAuthorizationRequest",
        summary = "Consultar um pedido de caução integrada",
        description =
            "O pedido com a situação, a validade, o capturado, o liberado e o cartão (bandeira e 4 últimos; nunca o " +
                "número). No Smart POS, `requestStatus` e `held` dizem o envio da order e se a pré-autorização está " +
                "segura à espera da conciliação. Exige `billing.folios.read`. Inexistente nesta conta: 404 " +
                "`CARD_AUTHORIZATION_REQUEST_NOT_FOUND`.",
    )
    fun get(
        @PathVariable folioId: UUID,
        @PathVariable id: UUID,
    ): CardAuthorizationRequestResponse =
        CardAuthorizationRequestResponse.of(requests.get(FolioId(folioId), CardAuthorizationRequestId(id)))
}
