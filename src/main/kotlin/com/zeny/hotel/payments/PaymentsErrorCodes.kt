package com.zeny.hotel.payments

import com.zeny.hotel.shared.ErrorCode

/** Códigos de erro estáveis do `payments` (ARCHITECTURE §7): um código publicado não muda de nome nem de sentido. */
object PaymentsErrorCodes {
    /**
     * 400: intenção com valor não positivo ou referência do provedor fora do formato (até 40 letras, dígitos, `.`,
     * `_` ou `-`, com menos de 13 dígitos: nunca um número de cartão).
     */
    val PAYMENT_INTENT_INVALID = ErrorCode("PAYMENT_INTENT_INVALID")

    /**
     * 409: transição fora do ciclo de vida da intenção (`PENDING → SUCCEEDED | FAILED | EXPIRED`): sair de um estado
     * final, ou vencer antes da validade ou sem ela.
     */
    val PAYMENT_INTENT_INVALID_TRANSITION = ErrorCode("PAYMENT_INTENT_INVALID_TRANSITION")

    /**
     * 422: devolução acima do disponível, que é o valor confirmado da intenção menos as devoluções pedidas ou
     * confirmadas (nada, se a intenção não está confirmada).
     */
    val PAYMENT_REFUND_EXCEEDS_CONFIRMED = ErrorCode("PAYMENT_REFUND_EXCEEDS_CONFIRMED")

    /**
     * 422: a intenção não é um Pix recebido que o provedor dela devolve: provedor sem devolução de Pix (o `MANUAL`), ou
     * intenção confirmada sem `endToEndId`.
     */
    val PAYMENT_REFUND_NOT_SUPPORTED = ErrorCode("PAYMENT_REFUND_NOT_SUPPORTED")

    /** 422: devolução de uma intenção não confirmada (pendente, recusada ou vencida). */
    val PAYMENT_REFUND_INTENT_NOT_CONFIRMED = ErrorCode("PAYMENT_REFUND_INTENT_NOT_CONFIRMED")

    /** 422: o provedor da intenção está sem conexão (desligado ou sem credencial) para devolver. */
    val PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED = ErrorCode("PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")

    /** 404: o código não tem adaptador integrado registrado (o `MANUAL` não tem configuração). */
    val PAYMENT_PROVIDER_NOT_FOUND = ErrorCode("PAYMENT_PROVIDER_NOT_FOUND")

    /** 422: ligar o provedor sem `clientId` ou sem segredo. */
    val PAYMENT_PROVIDER_SETTINGS_INCOMPLETE = ErrorCode("PAYMENT_PROVIDER_SETTINGS_INCOMPLETE")

    /** 422: trocar de ambiente exige informar o segredo de novo (a credencial de um ambiente não vai para o outro). */
    val PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE =
        ErrorCode("PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE")

    /** 422: o adaptador do provedor não aceita o ambiente pedido (o provedor falso recusa a produção, D9). */
    val PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED = ErrorCode("PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED")

    /**
     * 409: transição fora do ciclo de vida do pedido ao provedor (`PENDING → SENT | FAILED`, `FAILED → PENDING` pelo
     * reenvio, `FAILED → DISMISSED` pelo encerramento): reenviar ou encerrar um pedido que não falhou, ou mexer num
     * pedido enviado ou encerrado.
     */
    val PAYMENT_REQUEST_INVALID_TRANSITION = ErrorCode("PAYMENT_REQUEST_INVALID_TRANSITION")

    /** 404: o pedido ao provedor não existe. */
    val PAYMENT_REQUEST_NOT_FOUND = ErrorCode("PAYMENT_REQUEST_NOT_FOUND")

    /** 422: cobrança Pix sem provedor Pix escolhido, ou com ele sem conexão (desligado ou sem credencial). */
    val PAYMENT_PIX_NOT_CONFIGURED = ErrorCode("PAYMENT_PIX_NOT_CONFIGURED")

    /**
     * 422: o cartão TEF novo está desligado (`zeny.payments.tef.enabled`); a intenção já criada segue aceitando o
     * reporte do terminal até vencer.
     */
    val PAYMENT_TEF_NOT_ENABLED = ErrorCode("PAYMENT_TEF_NOT_ENABLED")

    /** 422: o valor que o terminal reportou não é o da intenção; nada é gravado. */
    val CARD_AMOUNT_MISMATCH = ErrorCode("CARD_AMOUNT_MISMATCH")

    /**
     * 409: o terminal e o NSU do reporte já estão gravados com outros dados ou para outra intenção (inclusive a corrida
     * entre dois reportes do mesmo par). O par já está gravado: quem reportou **não** desfaz a venda no terminal por
     * este código; repete o reporte original ou escala.
     */
    val CARD_REPORT_CONFLICT = ErrorCode("CARD_REPORT_CONFLICT")

    /** 422: cartão Smart POS sem provedor de cartão escolhido, ou com ele sem conexão (desligado ou sem credencial). */
    val PAYMENT_CARD_PROVIDER_NOT_CONFIGURED = ErrorCode("PAYMENT_CARD_PROVIDER_NOT_CONFIGURED")

    /**
     * 400: o apelido do terminal da intenção Smart POS não está em `zeny.payments.smart-pos.terminals` (referência
     * inexistente no corpo, com o campo `terminal`).
     */
    val CARD_TERMINAL_UNKNOWN = ErrorCode("CARD_TERMINAL_UNKNOWN")
}
