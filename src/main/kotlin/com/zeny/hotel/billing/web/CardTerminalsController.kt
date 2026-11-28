package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.shared.ApiV1Controller
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping

/**
 * Os terminais Smart POS para o cliente (D5 da E22 do M7): os apelidos que o pedido de recebimento aceita em
 * `card.terminal`, para quem pede o recebimento (`billing.payments.receive`). Nunca o id do terminal no adquirente; os
 * terminais do TEF não são cadastrados no servidor.
 */
@ApiV1Controller
@RequestMapping("/card-terminals")
@Tag(name = BILLING_TAG, description = BILLING_TAG_DESCRIPTION)
class CardTerminalsController(
    private val receipts: ReceiptRequestService,
) {
    @GetMapping
    @Operation(
        operationId = "listCardTerminals",
        summary = "Listar os terminais Smart POS",
        description =
            "Os terminais Smart POS configurados, em ordem, cada um com o apelido (`terminal`) que vai em " +
                "`card.terminal` no pedido de recebimento; nunca o id do terminal no adquirente. Vazia sem provedor " +
                "de cartão com conexão (desligado ou sem credencial). Os terminais do TEF não são cadastrados no " +
                "servidor. Exige `billing.payments.receive`.",
    )
    fun list(): List<CardTerminalResponse> = receipts.cardTerminals().map(::CardTerminalResponse)
}
