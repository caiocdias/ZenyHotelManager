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
     * 422: a intenção não é um Pix recebido nem uma venda Smart POS que o provedor dela devolve: provedor sem devolução
     * de Pix (o `MANUAL`), intenção confirmada sem `endToEndId` (o cartão TEF), ou venda Smart POS segura ou sem order
     * enviada.
     */
    val PAYMENT_REFUND_NOT_SUPPORTED = ErrorCode("PAYMENT_REFUND_NOT_SUPPORTED")

    /** 422: devolução de uma intenção não confirmada (pendente, recusada ou vencida). */
    val PAYMENT_REFUND_INTENT_NOT_CONFIRMED = ErrorCode("PAYMENT_REFUND_INTENT_NOT_CONFIRMED")

    /** 422: o provedor da intenção está sem conexão (desligado ou sem credencial) para devolver. */
    val PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED = ErrorCode("PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")

    /**
     * 422: estorno da venda de cartão Smart POS (E24 do M7) que não é o total: valor diferente do confirmado da
     * intenção, ou já há devolução não recusada nela (o adquirente só reembolsa a order por inteiro, uma vez).
     */
    val PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED = ErrorCode("PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED")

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
     * 422: o provedor não recebe webhook (o `ITAU`, que chama o callback com mTLS; E09 do M7) e confirma só pela
     * consulta: não há segredo de webhook a gerar.
     */
    val PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED = ErrorCode("PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED")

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
     * entre dois reportes do mesmo par), ou já estão gravados em outro tipo (venda, captura, pré-autorização ou
     * liberação, E19 do M7). O par já está gravado: quem reportou **não** desfaz a venda no terminal por este código;
     * repete o reporte original ou escala.
     */
    val CARD_REPORT_CONFLICT = ErrorCode("CARD_REPORT_CONFLICT")

    /** 422: cartão Smart POS sem provedor de cartão escolhido, ou com ele sem conexão (desligado ou sem credencial). */
    val PAYMENT_CARD_PROVIDER_NOT_CONFIGURED = ErrorCode("PAYMENT_CARD_PROVIDER_NOT_CONFIGURED")

    /**
     * 400: o apelido do terminal da intenção Smart POS não está em `zeny.payments.smart-pos.terminals` (referência
     * inexistente no corpo, com o campo `terminal`).
     */
    val CARD_TERMINAL_UNKNOWN = ErrorCode("CARD_TERMINAL_UNKNOWN")

    /**
     * 400: token de cartão para garantia fora do formato (o token do provedor, a bandeira, os 4 últimos, o titular ou a
     * validade) ou cartão já vencido no fuso do hotel, com o campo. O valor que parece um número de cartão é
     * `CARD_NUMBER_NOT_ACCEPTED`.
     */
    val PAYMENT_CARD_TOKEN_INVALID = ErrorCode("PAYMENT_CARD_TOKEN_INVALID")

    /** 404: o token de cartão não existe ou não é do dono informado. */
    val CARD_TOKEN_NOT_FOUND = ErrorCode("CARD_TOKEN_NOT_FOUND")

    /**
     * 409: o token de cartão já foi removido ou expurgado (inclusive por outra remoção ou pelo expurgo ao mesmo tempo).
     */
    val CARD_TOKEN_NOT_ACTIVE = ErrorCode("CARD_TOKEN_NOT_ACTIVE")

    /** 422: a pré-autorização de cartão só existe no terminal TEF; o Smart POS não a tem. */
    val CARD_AUTHORIZATION_MODE_NOT_SUPPORTED = ErrorCode("CARD_AUTHORIZATION_MODE_NOT_SUPPORTED")

    /** 409: a pré-autorização não está `AUTHORIZED` (pendente, recusada, capturada ou liberada): não se captura. */
    val CARD_AUTHORIZATION_NOT_ACTIVE = ErrorCode("CARD_AUTHORIZATION_NOT_ACTIVE")

    /**
     * 422: a pré-autorização venceu (a `AUTHORIZED` de validade passada, ou a `PENDING` que o job venceu): não se
     * captura; a liberação ainda vale para a `AUTHORIZED` vencida pela validade.
     */
    val CARD_AUTHORIZATION_EXPIRED = ErrorCode("CARD_AUTHORIZATION_EXPIRED")

    /** 409: a pré-autorização já tem uma captura pendente; espere o reporte dela ou o vencimento. */
    val CARD_CAPTURE_IN_PROGRESS = ErrorCode("CARD_CAPTURE_IN_PROGRESS")

    /**
     * 409: a pré-autorização Smart POS já tem a liberação pedida (o cancelamento da order, qualquer que seja a situação
     * do pedido); não se captura, e o valor só se libera pela confirmação da liberação (E26 do M7).
     */
    val CARD_RELEASE_IN_PROGRESS = ErrorCode("CARD_RELEASE_IN_PROGRESS")

    /** 422: o valor da captura passa do pré-autorizado. */
    val CARD_CAPTURE_EXCEEDS_AUTHORIZED = ErrorCode("CARD_CAPTURE_EXCEEDS_AUTHORIZED")

    /**
     * 422: a conciliação pela porta de um provedor que não dá as transações (o `MANUAL`, o `TEF`) ou que está sem
     * conexão (desligado ou sem credencial).
     */
    val RECONCILIATION_SOURCE_UNAVAILABLE = ErrorCode("RECONCILIATION_SOURCE_UNAVAILABLE")

    /** 502: a leitura das transações no provedor falhou ou estourou o prazo; nada foi gravado. */
    val RECONCILIATION_SOURCE_FAILED = ErrorCode("RECONCILIATION_SOURCE_FAILED")

    /**
     * 400: o extrato CSV foi recusado inteiro (formato desconhecido, cabeçalho, linha inválida, tamanho ou célula com
     * cara de número de cartão), com a lista de linhas e motivos fixos, nunca o conteúdo de uma célula.
     */
    val RECONCILIATION_STATEMENT_INVALID = ErrorCode("RECONCILIATION_STATEMENT_INVALID")

    /** 422: resolver um item casado (`MATCHED`), que não é divergência. */
    val RECONCILIATION_ITEM_NOT_DIVERGENT = ErrorCode("RECONCILIATION_ITEM_NOT_DIVERGENT")

    /**
     * 409: a divergência já foi resolvida (inclusive pela corrida de duas resoluções). Para quem repetiu o próprio
     * pedido, equivale a concluída.
     */
    val RECONCILIATION_DIVERGENCE_ALREADY_RESOLVED = ErrorCode("RECONCILIATION_DIVERGENCE_ALREADY_RESOLVED")

    /** 404: a execução ou o item da conciliação não existe. */
    val RECONCILIATION_NOT_FOUND = ErrorCode("RECONCILIATION_NOT_FOUND")

    /** 404: a divergência gravada do caminho (fonte e id) não existe (E31 do M7). */
    val RECORDED_DISCREPANCY_NOT_FOUND = ErrorCode("RECORDED_DISCREPANCY_NOT_FOUND")

    /** 422: nenhuma execução da conciliação cobriu a divergência gravada; concilie o período antes de resolvê-la. */
    val RECORDED_DISCREPANCY_NOT_RECONCILED = ErrorCode("RECORDED_DISCREPANCY_NOT_RECONCILED")

    /**
     * 409: a divergência gravada já foi resolvida (inclusive pela corrida de duas resoluções). Para quem repetiu o
     * próprio pedido, equivale a concluída.
     */
    val RECORDED_DISCREPANCY_ALREADY_RESOLVED = ErrorCode("RECORDED_DISCREPANCY_ALREADY_RESOLVED")

    /** 404: a intenção do caminho da resolução de uma intenção segura (E29 do M7) não existe. */
    val PAYMENT_INTENT_NOT_FOUND = ErrorCode("PAYMENT_INTENT_NOT_FOUND")

    /** 400: o item da conciliação do corpo da confirmação não existe (erro no campo `reconciliationItemId`). */
    val HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM = ErrorCode("HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM")

    /** 400: a execução da conciliação do corpo do encerramento não existe (erro no campo `reconciliationRunId`). */
    val HELD_INTENT_UNKNOWN_RECONCILIATION_RUN = ErrorCode("HELD_INTENT_UNKNOWN_RECONCILIATION_RUN")

    /**
     * 422: a intenção não é uma venda segura pendente e sem resolução (não segura, já final): nem confirmar nem
     * encerrar.
     */
    val PAYMENT_INTENT_NOT_HELD = ErrorCode("PAYMENT_INTENT_NOT_HELD")

    /**
     * 422: a prova da conciliação não serve: execução que não cobre a validade, de outro provedor ou do extrato, item
     * que não casa a intenção, ou, no encerramento, transação que a paga. Nada é gravado nem o token é consumido.
     */
    val HELD_INTENT_PROOF_MISMATCH = ErrorCode("HELD_INTENT_PROOF_MISMATCH")

    /** 422: no Smart POS, a consulta ao adquirente achou uma order ainda não final: não se encerra. */
    val HELD_INTENT_ORDER_NOT_FINAL = ErrorCode("HELD_INTENT_ORDER_NOT_FINAL")

    /** 409: a intenção segura já foi confirmada ou encerrada (inclusive pela corrida de duas resoluções). */
    val PAYMENT_INTENT_ALREADY_RESOLVED = ErrorCode("PAYMENT_INTENT_ALREADY_RESOLVED")

    /** 502: a consulta ao adquirente para a resolução da intenção segura falhou; nada foi gravado. */
    val HELD_INTENT_CONSULTATION_FAILED = ErrorCode("HELD_INTENT_CONSULTATION_FAILED")

    /** 404: a pré-autorização Smart POS do caminho da resolução da pré-autorização segura (E30 do M7) não existe. */
    val CARD_AUTHORIZATION_NOT_FOUND = ErrorCode("CARD_AUTHORIZATION_NOT_FOUND")

    /** 422: a pré-autorização não está segura (ou já foi resolvida): nem confirmar nem encerrar (E30 do M7). */
    val CARD_AUTHORIZATION_NOT_HELD = ErrorCode("CARD_AUTHORIZATION_NOT_HELD")
}
