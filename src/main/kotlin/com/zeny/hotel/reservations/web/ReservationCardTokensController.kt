package com.zeny.hotel.reservations.web

import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.reservations.ReservationId
import com.zeny.hotel.reservations.application.ReservationCardTokens
import com.zeny.hotel.shared.ApiV1Controller
import com.zeny.hotel.shared.Idempotent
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
import java.util.UUID

/**
 * O token de cartão para garantia da reserva (M7 E20, RF-PAG-04; D4): listar exige `reservations.reservations.read`;
 * registrar e remover, `reservations.reservations.manage` com `Idempotency-Key`. Não há `DELETE`: a remoção é um
 * `POST` que muda a situação. Nenhuma resposta traz o token do provedor; as de escrita também não trazem o titular.
 */
@ApiV1Controller
@RequestMapping("/reservations/{id}/card-tokens")
@Tag(name = RESERVATIONS_TAG, description = RESERVATIONS_TAG_DESCRIPTION)
class ReservationCardTokensController(
    private val cardTokens: ReservationCardTokens,
) {
    @GetMapping
    @Operation(
        operationId = "listReservationCardTokens",
        summary = "Listar os tokens de cartão da reserva",
        description =
            "Os tokens de cartão para garantia da reserva, do mais novo ao mais antigo, em qualquer situação da " +
                "reserva e do token. Traz a bandeira, os 4 últimos, a validade, a situação e o prazo de expurgo; o " +
                "titular só no token `ACTIVE`; **nunca** o token do provedor. Exige " +
                "`reservations.reservations.read`. Reserva inexistente: 404 `RESERVATION_NOT_FOUND`.",
    )
    fun list(
        @PathVariable id: UUID,
    ): CardTokensResponse = CardTokensResponse(cardTokens.list(ReservationId(id)).map(CardTokenListItemResponse::of))

    @PostMapping
    @Idempotent
    @Operation(
        operationId = "registerReservationCardToken",
        summary = "Registrar um token de cartão na reserva",
        description =
            "Guarda cifrado o token que o componente do provedor gerou, com a bandeira, os 4 últimos, o titular e a " +
                "validade. **Nunca** o número do cartão nem o CVV: o que parecer número de cartão em qualquer " +
                "campo é 400 `CARD_NUMBER_NOT_ACCEPTED`, sem eco e sem gravar. Exige " +
                "`reservations.reservations.manage` e `Idempotency-Key` (repetir devolve a mesma resposta, que não " +
                "leva o token nem o titular). Reserva inexistente: 404 `RESERVATION_NOT_FOUND`; encerrada, " +
                "cancelada ou no-show: 409 `RESERVATION_CARD_TOKEN_NOT_ALLOWED`; campo fora do formato ou cartão " +
                "vencido: 400 `PAYMENT_CARD_TOKEN_INVALID` ou `VALIDATION_FAILED` (com o campo); sem provedor de " +
                "cartão com conexão: 422 `PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`.",
    )
    @ApiResponse(responseCode = "201", description = "O token guardado, sem o token do provedor nem o titular.")
    fun register(
        @PathVariable id: UUID,
        @Valid @RequestBody request: CardTokenRequest,
    ): ResponseEntity<CardTokenResponse> =
        ResponseEntity
            .status(HttpStatus.CREATED)
            .body(CardTokenResponse.of(cardTokens.register(ReservationId(id), request.toCommand())))

    @PostMapping("/{tokenId}/remove")
    @Idempotent
    @Operation(
        operationId = "removeReservationCardToken",
        summary = "Remover um token de cartão da reserva",
        description =
            "`ACTIVE` vira `REMOVED` e o token e o titular são apagados na hora (ficam a bandeira, os 4 últimos e " +
                "a validade). Vale em qualquer situação da reserva. Exige `reservations.reservations.manage` e " +
                "`Idempotency-Key`. Reserva inexistente: 404 `RESERVATION_NOT_FOUND`; token inexistente ou de " +
                "outra reserva: 404 `CARD_TOKEN_NOT_FOUND`; já removido ou expurgado: 409 `CARD_TOKEN_NOT_ACTIVE`.",
    )
    fun remove(
        @PathVariable id: UUID,
        @PathVariable tokenId: UUID,
    ): CardTokenResponse = CardTokenResponse.of(cardTokens.remove(ReservationId(id), CardTokenId(tokenId)))
}
