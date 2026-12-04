package com.zeny.hotel.payments

import com.zeny.hotel.shared.CardNumbers
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.TypedId
import com.zeny.hotel.shared.UuidV7
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * API pública do `payments` (H1 do M3, M3 E08): toda cobrança passa por uma intenção de pagamento ([start]) com a
 * finalidade e o destino **opacos** (o `payments` não conhece contas, comandas nem parcelas) e um provedor. O provedor
 * `MANUAL` (RF-PAG-03: maquininha não integrada, Pix ou dinheiro conferidos por quem opera) confirma na hora; os do
 * M7 (Pix com PSP, cartão integrado) confirmam depois. A intenção confirmada publica [PaymentSucceeded] pelo outbox, na
 * transação de quem a iniciou. **Não confere permissão** (quem chama já se autorizou); a escrita é auditada
 * (`payments.payment-intent.start`) em nome do ator corrente, ou do sistema.
 */
@Suppress("TooManyFunctions") // a API pública inteira do módulo: intenção, Pix, devolução e cartão
interface PaymentsApi {
    /**
     * Inicia a intenção e a submete ao provedor ([NewPaymentIntent.provider]): com o `MANUAL`, ela volta já
     * `SUCCEEDED`, com a referência informada ([NewPaymentIntent.reference]), e [PaymentSucceeded] fica no outbox da
     * transação de quem chama (desfeita, nada fica). Chame dentro da transação de escrita do caso de uso. Provedor
     * desconhecido: `IllegalArgumentException` (erro de programação). Valor não positivo ou referência fora do formato
     * (até 40 letras, dígitos, `.`, `_` ou `-`, com menos de 13 dígitos: nunca um número de cartão, RNF-10), ou
     * validade ([NewPaymentIntent.expiresAt]) no `MANUAL` ou que não seja depois de agora:
     * `400 PAYMENT_INTENT_INVALID`.
     */
    fun start(intent: NewPaymentIntent): PaymentIntentSummary

    /** A intenção; `null` se não existe. */
    fun intent(id: PaymentIntentId): PaymentIntentSummary?

    /**
     * As intenções de [ids] como em [intent], numa leitura de tamanho fixo (E33 do M7: as listas não consultam por
     * linha); as inexistentes ficam de fora.
     */
    fun intents(ids: Collection<PaymentIntentId>): Map<PaymentIntentId, PaymentIntentSummary>

    /**
     * Inicia uma cobrança Pix (D1 da E02 do M7): cria a intenção pendente no provedor Pix escolhido
     * (`zeny.payments.pix-provider`), com o `txid` gerado pelo servidor e a validade de agora mais
     * [PixChargeRequest.expiresIn], e enfileira a criação da cobrança no provedor. Nada sai para o provedor aqui: chame
     * dentro da transação de escrita do caso de uso e, depois que ela retorna (nunca num `afterCommit`),
     * [sendPixCharge]. Devolve a cobrança pendente, sem copia-e-cola. Sem provedor Pix escolhido, ou ele sem conexão
     * (desligado ou sem credencial): `422 PAYMENT_PIX_NOT_CONFIGURED`. Validade fora de 1 minuto a 7 dias, ou valor não
     * positivo: `400 PAYMENT_INTENT_INVALID`.
     */
    fun startPixCharge(request: PixChargeRequest): PixChargeView

    /**
     * Envia ao provedor a cobrança Pix da intenção [intentId] iniciada por [startPixCharge] e a devolve relida:
     * enviada, com o copia-e-cola; ainda pendente (o envio é repetido depois pelo job, com conciliação), ou com o
     * pedido recusado. **Fora de transação** (dentro de uma: `IllegalStateException`). Intenção sem cobrança Pix:
     * `IllegalArgumentException` (erro de programação).
     */
    fun sendPixCharge(intentId: PaymentIntentId): PixChargeView

    /** A cobrança Pix da intenção [intentId]; `null` se ela não existe ou não é uma cobrança Pix. */
    fun pixCharge(intentId: PaymentIntentId): PixChargeView?

    /** As cobranças Pix de [intentIds] como em [pixCharge], numa leitura de tamanho fixo (E33 do M7). */
    fun pixCharges(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, PixChargeView>

    /**
     * Pede a devolução de [amount] (positivo) de um Pix recebido, ou o estorno de uma venda Smart POS, a intenção
     * [intentId] (D1 da E16 do M7): grava a devolução, a verificação dela pela consulta ao provedor e o pedido ao
     * provedor **da intenção** (nunca o Pix escolhido agora). Nada sai para o provedor aqui: chame dentro da
     * transação de escrita do caso de uso e, depois que ela retorna (nunca num `afterCommit`), [sendRefund]. Devolve a
     * devolução pedida. Recusas do Pix, nesta ordem, sem gravar nada: intenção inexistente,
     * `IllegalArgumentException` (erro de programação); provedor sem devolução de Pix (o `MANUAL`),
     * `422 PAYMENT_REFUND_NOT_SUPPORTED`; intenção não confirmada (pendente, recusada ou vencida),
     * `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; confirmada sem `endToEndId` (não é um Pix recebido),
     * `422 PAYMENT_REFUND_NOT_SUPPORTED`; provedor da intenção sem conexão (desligado ou sem credencial),
     * `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; acima do disponível (o confirmado menos as devoluções pedidas ou
     * confirmadas), `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`.
     *
     * **Venda de cartão Smart POS** (E24 do M7): o estorno é o reembolso total da order da intenção no adquirente,
     * enviado e verificado como a devolução do Pix (os mesmos `PaymentRefunded` e `PaymentRefundFailed`). Recusas,
     * nesta ordem, sem gravar nada: provedor sem terminal, `422 PAYMENT_REFUND_NOT_SUPPORTED`; intenção não confirmada
     * (inclusive a pendente segura), `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; confirmada e segura, ou sem order
     * enviada, `422 PAYMENT_REFUND_NOT_SUPPORTED`; provedor sem conexão, `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`;
     * valor diferente do confirmado, ou já com devolução não recusada, `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` (na
     * corrida de dois pedidos, o segundo pode receber `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`).
     *
     * **Venda ou captura de cartão TEF** (E25 do M7): o estorno é só total e não tem provedor a chamar: grava a
     * devolução `REQUESTED` e o prazo do reporte do terminal (`zeny.payments.tef.intent-validity` depois do pedido,
     * [RefundView.expiresAt]), sem verificação pela consulta e sem pedido ao provedor; o [RefundView.requestStatus] é
     * [RefundRequestStatus.CLIENT_REPORT]. Passado o prazo sem reporte, o job do TEF recusa a devolução com
     * `TEF_REFUND_EXPIRED` (`PaymentRefundFailed`). Recusas, nesta ordem, sem gravar nada: intenção não confirmada,
     * `422 PAYMENT_REFUND_INTENT_NOT_CONFIRMED`; TEF desligado, `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`; valor
     * diferente do confirmado, ou já com devolução não recusada, `422 PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED` (na
     * corrida de dois pedidos, o segundo pode receber `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`).
     */
    fun requestRefund(
        intentId: PaymentIntentId,
        amount: Money,
    ): RefundView

    /**
     * Envia ao provedor a devolução [refundId] pedida por [requestRefund] e a devolve relida: enviada, ainda pendente
     * (o envio é repetido depois pelo job, com conciliação; inclusive com o provedor fora do ar), ou com o pedido
     * recusado. Repetido, não envia de novo. **Fora de transação** (dentro de uma: `IllegalStateException`). Devolução
     * sem pedido ao provedor: `IllegalArgumentException` (erro de programação). O estorno TEF não envia nada (o
     * terminal reporta o resultado): devolve a devolução relida e nunca lança por ser TEF.
     */
    fun sendRefund(refundId: UUID): RefundView

    /** A devolução [refundId] pedida por [requestRefund]; `null` se ela não existe ou não foi pedida por aqui. */
    fun refund(refundId: UUID): RefundView?

    /** As devoluções de [refundIds] como em [refund], numa leitura de tamanho fixo (E33 do M7). */
    fun refunds(refundIds: Collection<UUID>): Map<UUID, RefundView>

    /**
     * Aplica o [report] do terminal ao estorno TEF [refundId] pedido por [requestRefund] (E25 do M7), no contrato de
     * duas fases (como [reportCardResult]: o cliente só dá o estorno por feito depois de a resposta dizer que ele foi
     * gravado), idempotente por terminal e NSU normalizados: o mesmo reporte de novo devolve o mesmo resultado, sem
     * segundo efeito nem evento. Trava a intenção e depois a devolução (a ordem do pedido e do vencimento pelo job).
     * Aprovado com a devolução `REQUESTED` (também com o prazo do reporte passado e o job ainda não rodado): grava o
     * reporte e confirma a devolução, com [PaymentRefunded] no outbox ([CardReportOutcome.RECORDED]). Aprovado com a
     * devolução `FAILED` (vencida pelo job ou recusada): o terminal já devolveu, então o reporte fica gravado e a
     * divergência `REFUNDED_AFTER_FAILURE` também (uma por devolução), sem evento ([CardReportOutcome.DISCREPANCY]);
     * aprovado com ela já `SUCCEEDED` por outro NSU: o reporte fica gravado, sem outro efeito (a conciliação é da E05;
     * [CardReportOutcome.DISCREPANCY]). Recusado com a devolução `REQUESTED`: grava o reporte e a devolução passa a
     * `FAILED` com `TEF_REFUND_DECLINED` ([PaymentRefundFailed]; [CardReportOutcome.DECLINED]); recusado com ela já
     * final, nada é gravado ([CardReportOutcome.DECLINED]). O TEF desligado depois do pedido não muda nada: o estorno
     * pedido segue aceitando o reporte. Recusas, sem gravar nada: o par já gravado com outros dados ou para outra
     * devolução (inclusive a corrida entre dois reportes), ou já gravado como venda, captura, pré-autorização ou
     * liberação, `409 CARD_REPORT_CONFLICT`; valor diferente do da devolução (sem o par gravado), `422
     * CARD_AMOUNT_MISMATCH`. Devolução inexistente ou que não é estorno TEF: `IllegalArgumentException` (erro de
     * programação). Não confere permissão.
     */
    fun reportCardRefundResult(
        refundId: UUID,
        report: CardReport,
    ): CardReportOutcome

    /**
     * Se o `payments` devolve o recebimento da intenção [intentId] pelo provedor dela (D5 da E03 do M7), para o
     * `billing` decidir se o reembolso manual de um recebimento integrado passa: [RefundSupport.SUPPORTED] (um Pix
     * confirmado, com `endToEndId`, ou uma venda Smart POS confirmada, não segura e com a order enviada, de um provedor
     * com conexão (E24 do M7), ou um cartão TEF confirmado, venda ou captura, com o TEF ligado (E25 do M7: o estorno é
     * feito no terminal e reportado pelo cliente): a devolução vai por [requestRefund]),
     * [RefundSupport.PROVIDER_NOT_CONFIGURED] (o mesmo recebimento, com o provedor desligado ou sem credencial, ou o
     * TEF desligado: nada o devolve agora) e [RefundSupport.NOT_SUPPORTED] (não há devolução: o `MANUAL`, o cartão TEF
     * não confirmado, o Pix sem `endToEndId`, a venda Smart POS segura ou a intenção não confirmada). **Não grava
     * nada** (nem trilha). Intenção inexistente: `IllegalArgumentException` (erro de programação).
     */
    fun refundSupport(intentId: PaymentIntentId): RefundSupport

    /**
     * Se a recusa da devolução [refundId] pedida por [requestRefund] está provada (E32 do M7), para o `billing` aceitar
     * o reembolso manual de um recebimento que o provedor não devolveu: a devolução `FAILED` com a recusa definitiva do
     * provedor (`PROVIDER_NOT_DONE`), a recusa do estorno reportada pelo terminal TEF (`TEF_REFUND_DECLINED`) ou o
     * pedido ao provedor dispensado com a prova de que nada saiu (`REQUEST_DISMISSED`), e sem a divergência
     * `REFUNDED_AFTER_FAILURE` (o dinheiro saiu depois da recusa). O estorno TEF vencido sem reporte, a devolução
     * nunca enviada por falta de conexão, a pedida, a confirmada e a inexistente: `false`. **Não grava nada.**
     */
    fun refundRefusalProven(refundId: UUID): Boolean

    /**
     * Inicia uma intenção de cartão, pelo [CardIntentRequest.mode].
     *
     * **TEF** (D3 da E03 do M7): cria a intenção `PENDING` do provedor `TEF`, próprio e não integrado (sem credencial,
     * sem pedido ao provedor), com a validade de agora mais [CardIntentRequest.expiresIn] (padrão
     * `zeny.payments.tef.intent-validity`). Cartão TEF desligado: `422 PAYMENT_TEF_NOT_ENABLED`.
     *
     * **Smart POS** (D2 da E18 do M7): cria a intenção `PENDING` do provedor de cartão escolhido
     * (`zeny.payments.card-provider`), com a validade de agora mais [CardIntentRequest.expiresIn] (padrão
     * `zeny.payments.smart-pos.intent-validity`), a referência gerada pelo servidor, a operação no terminal do
     * [CardIntentRequest.terminal] (o apelido de `zeny.payments.smart-pos.terminals`, resolvido aqui para o id do
     * terminal no adquirente) e o pedido da criação da order. Nada sai para o provedor aqui: depois que a transação
     * retorna (nunca num `afterCommit`), [sendTerminalOperation]. Sem provedor de cartão escolhido, ou ele sem conexão:
     * `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido fora da configuração:
     * `400 CARD_TERMINAL_UNKNOWN` (referência inexistente no corpo, com o campo `terminal`).
     *
     * Chame dentro da transação de escrita do caso de uso. Validade fora de 1 a 60 minutos, valor não positivo, TEF com
     * terminal ou Smart POS sem terminal: `400 PAYMENT_INTENT_INVALID`. Nos recusados nada é gravado.
     */
    fun startCardIntent(request: CardIntentRequest): CardIntentView

    /**
     * Envia ao terminal a operação da intenção [intentId] iniciada por [startCardIntent] no modo Smart POS (D2 da E18
     * do M7) e a devolve relida: o pedido enviado, ainda pendente (o envio é repetido depois pelo job, com conciliação
     * pela busca) ou recusado (intenção que já não está `PENDING`, ou vencida). Só leva a order: quem confirma o
     * pagamento é a verificação pela consulta. **Fora de transação** (dentro de uma: `IllegalStateException`).
     * Intenção sem operação de terminal: `IllegalArgumentException` (erro de programação).
     */
    fun sendTerminalOperation(intentId: PaymentIntentId): TerminalOperationView

    /** A operação de terminal da intenção [intentId]; `null` se ela não existe ou não é uma operação de terminal. */
    fun terminalOperation(intentId: PaymentIntentId): TerminalOperationView?

    /** As operações de terminal de [intentIds] como em [terminalOperation], numa leitura fixa (E33 do M7). */
    fun terminalOperations(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, TerminalOperationView>

    /**
     * Os terminais Smart POS que o cliente pode escolher em [startCardIntent] (D5 da E22 do M7): os apelidos de
     * `zeny.payments.smart-pos.terminals`, em ordem, nunca o id do terminal no adquirente. Vazia sem provedor de cartão
     * escolhido ou com ele sem conexão (desligado ou sem credencial), como o `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`
     * de [startCardIntent]. Os terminais do TEF não são cadastrados no servidor. **Não grava nada.**
     */
    fun cardTerminals(): List<CardTerminalView>

    /**
     * Aplica o resultado que o terminal TEF reportou para a intenção [intentId] (D3 da E03 do M7; o **contrato de duas
     * fases**: o cliente só confirma a venda no terminal depois de a resposta dizer que ela foi gravada). Escrita
     * idempotente por terminal e NSU normalizados (maiúsculas, sem espaços nas pontas): o mesmo reporte de novo devolve
     * o mesmo resultado, sem segundo evento. Aprovado numa intenção `PENDING`: grava a transação, a intenção passa a
     * `SUCCEEDED` (sem `providerReference`: o NSU fica só na transação) e [PaymentSucceeded] vai para o outbox
     * ([CardReportOutcome.RECORDED]). Recusado numa intenção `PENDING`: grava a recusa e a intenção passa a `FAILED`
     * com `TEF_DECLINED` ([CardReportOutcome.DECLINED]); recusado de novo, ou com a intenção já final, não grava nada.
     * Aprovado com o terminal e o NSU já gravados como recusa nesta intenção: a divergência
     * `CARD_APPROVED_AFTER_DECLINE` gravada uma vez, ligada à transação recusada ([CardReportOutcome.DISCREPANCY], E39
     * do M7). Recusas, sem gravar nada: valor diferente do da intenção, `422 CARD_AMOUNT_MISMATCH`; o terminal e o NSU
     * já gravados com outros dados ou para outra intenção (inclusive a corrida entre dois reportes), `409
     * CARD_REPORT_CONFLICT`. Intenção inexistente ou que não é do `TEF`: `IllegalArgumentException` (erro de
     * programação). Na intenção de captura de [startCardCapture] (E19 do M7), a transação é a `CAPTURE` e o aprovado
     * numa intenção `PENDING` também deixa a pré-autorização `CAPTURED`, com a sobra liberada. Um terminal e um NSU são
     * uma operação só no terminal: o par já gravado em outro tipo (a venda na captura e vice-versa, ou um reporte de
     * [reportCardAuthorizationResult], [reportCardAuthorizationRelease] ou [reportCardRefundResult]) também é `409
     * CARD_REPORT_CONFLICT`, sem gravar nada.
     */
    fun reportCardResult(
        intentId: PaymentIntentId,
        report: CardReport,
    ): CardReportOutcome

    /** As transações de cartão da intenção [intentId], da mais antiga à mais nova (uma intenção pode ter várias). */
    fun cardTransactions(intentId: PaymentIntentId): List<CardTransactionView>

    /**
     * As transações de cartão de [intentIds] como em [cardTransactions], numa leitura de tamanho fixo (E33 do M7); a
     * intenção sem transação fica de fora.
     */
    fun cardTransactions(intentIds: Collection<PaymentIntentId>): Map<PaymentIntentId, List<CardTransactionView>>

    /**
     * Inicia a pré-autorização de cartão no terminal TEF [request] (E19 do M7): um agregado próprio, que não é intenção
     * de pagamento e nunca publica [PaymentSucceeded]. Grava-a `PENDING`, com a janela do reporte de agora mais
     * [CardAuthorizationRequest.expiresIn] (padrão `zeny.payments.tef.intent-validity`). Recusas, sem gravar nada:
     * TEF desligado, `422 PAYMENT_TEF_NOT_ENABLED`; valor fora de 0,01 a 1.000.000,00 ou janela fora de 1 a 60 minutos,
     * `400 PAYMENT_INTENT_INVALID`; terminal no TEF, ou Smart POS sem terminal, `400 PAYMENT_INTENT_INVALID`.
     *
     * **Smart POS** (E23 do M7): [CardAuthorizationRequest.terminal] é o apelido de `zeny.payments.smart-
     * pos.terminals`; grava a pré-autorização `PENDING` com a janela do pedido de agora mais
     * [CardAuthorizationRequest.expiresIn] (padrão `zeny.payments.smart-pos.intent-validity`), a linha do terminal
     * (apelido e id do terminal no adquirente resolvido agora) e o pedido da order `MANUAL`, na transação de quem
     * chama; nada sai para o provedor aqui: depois que ela retorna (nunca num `afterCommit`), [sendCardAuthorization].
     * Sem provedor de cartão escolhido, ou ele sem conexão: `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido fora da
     * configuração: `400 CARD_TERMINAL_UNKNOWN`. O resultado do terminal não é reportável:
     * [reportCardAuthorizationResult] e [reportCardAuthorizationRelease] numa pré-autorização Smart POS são `422
     * CARD_AUTHORIZATION_MODE_NOT_SUPPORTED`, antes de qualquer outra conferência; a captura dela é a de
     * [startCardCapture] e a liberação, a de [releaseCardAuthorization] (E26 do M7).
     */
    fun startCardAuthorization(request: CardAuthorizationRequest): CardAuthorizationView

    /**
     * Envia ao terminal a order de pré-autorização [authorizationId] iniciada por [startCardAuthorization] no modo
     * Smart POS (E23 do M7) e devolve a leitura do terminal: o pedido enviado, ainda pendente (o envio é repetido
     * depois pelo job, com conciliação pela busca) ou recusado. Só leva a order `MANUAL`: quem confirma a pré-
     * autorização é a verificação pela consulta. **Fora de transação** (dentro de uma: `IllegalStateException`). Pré-
     * autorização que não é do Smart POS ou inexistente: `IllegalArgumentException` (erro de programação).
     */
    fun sendCardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView

    /** A leitura do terminal da pré-autorização [authorizationId]; `null` se ela não existe ou é do TEF. */
    fun cardAuthorizationTerminal(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView?

    /**
     * Aplica o [report] do terminal à pré-autorização [authorizationId], no contrato de duas fases do TEF (como
     * [reportCardResult]), idempotente por terminal e NSU normalizados. Aprovado numa `PENDING`: a pré-autorização
     * passa a `AUTHORIZED` com os dados do terminal e a validade de agora mais
     * `zeny.payments.tef.pre-authorization-validity` ([CardReportOutcome.RECORDED]); recusado, a `DECLINED`. Aprovado
     * com ela já final ou já aprovada por outro NSU: o reporte fica gravado e a pré-autorização não muda
     * ([CardReportOutcome.DISCREPANCY]). Recusado com ela final: nada gravado ([CardReportOutcome.DECLINED]).
     * Recusas: valor diferente sem o par gravado, `422 CARD_AMOUNT_MISMATCH`; o par já gravado com outros dados ou
     * para outra pré-autorização (inclusive a corrida), ou já gravado em outro tipo (uma venda, uma captura, uma
     * liberação ou um estorno), `409 CARD_REPORT_CONFLICT`, sem gravar nada. Pré-autorização inexistente:
     * `IllegalArgumentException`.
     */
    fun reportCardAuthorizationResult(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome

    /**
     * A pré-autorização [authorizationId]; `null` se não existe. Uma `AUTHORIZED` de validade passada sai `EXPIRED`,
     * sem escrita.
     */
    fun cardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationView?

    /**
     * As pré-autorizações **gravadas** `AUTHORIZED` a rever pelo fechamento do dia (M7 E28, D4): com a validade antes
     * de [to] (exclusive) e, no TEF, a partir de [from] (inclusive), porque a TEF vencida o emissor já liberou e fica
     * `AUTHORIZED` para sempre; a Smart POS vencida vem sempre, pois a order segura o valor até ser liberada. Em ordem
     * de validade e id, até [limit]. As de validade passada saem lidas `EXPIRED`, como em [cardAuthorization];
     * `PENDING`, `CAPTURED`, `RELEASED` e `DECLINED` nunca vêm. Sem trava e sem conferir permissão.
     */
    fun cardAuthorizationsToReview(
        from: Instant,
        to: Instant,
        limit: Int,
    ): List<CardAuthorizationView>

    /**
     * Inicia a captura da pré-autorização [authorizationId] (E19 do M7): trava a pré-autorização e cria a intenção TEF
     * `PENDING` de [amount], com a [purpose] dada, o destino da pré-autorização e a validade de agora mais
     * `zeny.payments.tef.intent-validity`, ligada a ela (`payment_intent.card_authorization_id`; a
     * [CardAuthorizationView.captureIntentId] é a mais recente). O terminal reporta a captura por [reportCardResult]
     * nessa intenção: aprovada, a intenção confirma o capturado ([PaymentSucceeded] do valor capturado) e a
     * pré-autorização passa a `CAPTURED`, com a sobra (o pré-autorizado menos o capturado) liberada; recusada, a
     * intenção falha e a pré-autorização segue `AUTHORIZED` (nova captura possível). Uma captura só por
     * pré-autorização. Recusas, nesta ordem e sem gravar nada: pré-autorização inexistente, `IllegalArgumentException`
     * (erro de programação); TEF desligado, `422 PAYMENT_TEF_NOT_ENABLED`; valor não positivo, `400
     * PAYMENT_INTENT_INVALID`; vencida (a `AUTHORIZED` de validade passada, ou a `PENDING` que o job já venceu), `422
     * CARD_AUTHORIZATION_EXPIRED`; em outra situação que não `AUTHORIZED` (inclusive a `PENDING` de janela do reporte
     * passada que o job ainda não venceu), `409 CARD_AUTHORIZATION_NOT_ACTIVE`; com uma captura pendente, `409
     * CARD_CAPTURE_IN_PROGRESS`; valor acima do pré-autorizado, `422 CARD_CAPTURE_EXCEEDS_AUTHORIZED`.
     *
     * **Smart POS** (E26 do M7): a intenção `PENDING` ([CardIntentView.mode] `SMART_POS`) é do provedor da
     * pré-autorização (o do pedido da order, não a seleção atual de `zeny.payments.card-provider`), com a referência do
     * servidor e a validade de agora mais `zeny.payments.smart-pos.intent-validity`; grava também o pedido da captura
     * da order e põe a verificação da pré-autorização devida agora; nada sai para o provedor aqui: depois que a
     * transação de quem chama termina, [sendCardCapture]. A captura só se confirma pela consulta à order (polling ou
     * webhook do terminal): capturada com o valor da intenção e o pagamento da pré-autorização, a intenção confirma o
     * capturado ([PaymentSucceeded]), a transação `CAPTURE` do provedor é gravada e a pré-autorização passa a
     * `CAPTURED`, com a sobra liberada. No lugar do `PAYMENT_TEF_NOT_ENABLED`: o provedor da pré-autorização sem
     * terminal ou sem conexão, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; a pré-autorização segura pela verificação da
     * order também é `409 CARD_AUTHORIZATION_NOT_ACTIVE`.
     */
    fun startCardCapture(
        authorizationId: CardAuthorizationId,
        amount: Money,
        purpose: PaymentPurpose,
    ): CardIntentView

    /**
     * Envia ao terminal a captura Smart POS da intenção [intentId] iniciada por [startCardCapture] (E26 do M7) e
     * devolve a intenção relida (segue `PENDING`: quem a confirma é a verificação pela consulta); se não sair, o job
     * dos pedidos a repete com a mesma chave. **Fora de transação** (dentro de uma: `IllegalStateException`). Intenção
     * inexistente ou sem o pedido da captura Smart POS: `IllegalArgumentException` (erro de programação).
     */
    fun sendCardCapture(intentId: PaymentIntentId): CardIntentView

    /**
     * Pede a liberação, sem captura, da pré-autorização Smart POS [authorizationId] (D6 da E26 do M7): grava o pedido
     * de cancelamento da order (`CANCEL_TERMINAL_AUTHORIZATION`, um por pré-autorização) e põe a verificação devida
     * agora; nada sai para o provedor aqui: depois que a transação de quem chama termina,
     * [sendCardAuthorizationRelease].
     * Só a consulta com a order `canceled` passa a pré-autorização a `RELEASED`, com o pré-autorizado todo liberado e
     * nenhum `PaymentSucceeded`. Recusas, nesta ordem e sem gravar nada: inexistente, `IllegalArgumentException`; TEF,
     * `422 CARD_AUTHORIZATION_MODE_NOT_SUPPORTED` (o TEF reporta por [reportCardAuthorizationRelease]); o provedor da
     * pré-autorização sem terminal ou sem conexão, `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; liberação já pedida com
     * a pré-autorização `AUTHORIZED` ou `RELEASED`: devolve a leitura sem gravar; segura pela verificação ou fora de
     * `AUTHORIZED` (a `AUTHORIZED` vencida pela validade é liberável: a order ainda reserva o valor), `409
     * CARD_AUTHORIZATION_NOT_ACTIVE`; captura pendente, `409 CARD_CAPTURE_IN_PROGRESS`. Com a liberação pedida,
     * [startCardCapture] é `409 CARD_RELEASE_IN_PROGRESS`, qualquer que seja a situação do pedido.
     */
    fun releaseCardAuthorization(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView

    /**
     * Envia ao terminal o cancelamento da order da liberação pedida por [releaseCardAuthorization] e devolve a leitura
     * do terminal relida (a pré-autorização segue `AUTHORIZED`: quem a libera é a verificação pela consulta); se não
     * sair, o job dos pedidos o repete com a mesma chave. **Fora de transação** (dentro de uma:
     * `IllegalStateException`). Pré-autorização inexistente ou sem liberação pedida: `IllegalArgumentException` (erro
     * de programação).
     */
    fun sendCardAuthorizationRelease(authorizationId: CardAuthorizationId): CardAuthorizationTerminalView

    /**
     * Aplica a liberação da pré-autorização [authorizationId] que o terminal TEF reportou ([report]; E19 do M7), no
     * contrato de duas fases, idempotente por terminal, NSU e o tipo `RELEASE`. Aprovada numa `AUTHORIZED` (também a
     * vencida pela validade; não a `PENDING` que o job venceu, que fica `DISCREPANCY`) sem captura pendente: passa a
     * `RELEASED`, com o pré-autorizado todo liberado ([CardReportOutcome.RECORDED]). Aprovada com uma captura pendente
     * ou com a pré-autorização fora de `AUTHORIZED`: o terminal já liberou, então o reporte fica gravado e a
     * pré-autorização não muda ([CardReportOutcome.DISCREPANCY], nunca `409`). Recusada: o reporte fica gravado e a
     * pré-autorização não muda ([CardReportOutcome.DECLINED]). Recusas: valor diferente do pré-autorizado sem o par
     * gravado, `422 CARD_AMOUNT_MISMATCH`; o par já gravado com outros dados ou para outra pré-autorização (inclusive a
     * corrida), ou já gravado em outro tipo (uma venda, uma captura, uma pré-autorização ou um estorno), `409
     * CARD_REPORT_CONFLICT`, sem gravar nada. Pré-autorização inexistente: `IllegalArgumentException`.
     */
    fun reportCardAuthorizationRelease(
        authorizationId: CardAuthorizationId,
        report: CardReport,
    ): CardReportOutcome

    /**
     * Guarda o token de cartão para garantia [token] (D2 da E20 do M7; RF-PAG-04, RNF-10), já conferido pelo
     * [NewCardToken]: o token e o titular vão cifrados em campo, com a bandeira, os 4 últimos, a validade, o dono
     * (opaco: o `payments` não confere a reserva) e o provedor de cartão escolhido (`zeny.payments.card-provider`) com
     * o ambiente da conexão dele. Nada sai para o provedor. Cartão vencido no fuso do hotel (vale até o fim do mês da
     * validade): `400 PAYMENT_CARD_TOKEN_INVALID` com o campo; sem provedor de cartão escolhido, ou ele sem conexão:
     * `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`. Nos recusados nada é gravado. A resposta nunca traz o token.
     */
    fun registerCardToken(token: NewCardToken): CardTokenView

    /** Os tokens de cartão do [owner], do mais novo ao mais antigo, em qualquer situação; nunca o token. */
    fun cardTokens(owner: CardTokenOwner): List<CardTokenView>

    /**
     * Remove o token [id] do [owner] (D2 da E20 do M7): `ACTIVE → REMOVED` sob a trava da linha, com o token e o
     * titular apagados na hora (ficam a bandeira, os 4 últimos e a validade). Inexistente ou de outro dono: `404
     * CARD_TOKEN_NOT_FOUND`; já removido ou expurgado (inclusive por outra remoção ou pelo expurgo ao mesmo tempo):
     * `409 CARD_TOKEN_NOT_ACTIVE`.
     */
    fun removeCardToken(
        owner: CardTokenOwner,
        id: CardTokenId,
    ): CardTokenView

    /**
     * Dá o prazo de expurgo pela finalidade (D3 da E20 do M7; LGPD) aos tokens `ACTIVE` do [owner] que ainda não têm:
     * `purgeAfter` = [endedAt] (o fim do dono, como o cancelamento, o check-out ou o no-show da reserva) mais
     * `zeny.payments.card-tokens.retention-after-end` (`P30D`, a janela da multa de no-show e do chargeback), sob a
     * trava de cada linha. Idempotente: o token que já tem prazo fica com ele, e o removido ou expurgado (inclusive ao
     * mesmo tempo) não ganha. Devolve quantos ganharam prazo. Auditado (`payments.card-token.schedule-purge`), uma
     * entrada por token, em nome do ator corrente ou do sistema; sem permissão (quem chama já se autorizou).
     */
    fun scheduleCardTokenPurge(
        owner: CardTokenOwner,
        endedAt: Instant,
    ): Int

    /**
     * Limpa, sob a trava de cada linha, o prazo de expurgo pela finalidade dos tokens `ACTIVE` do [owner] (D3 da E20 do
     * M7: o dono voltou a precisar da garantia, como a reserva reativada); o teto pela validade do cartão continua.
     * Devolve quantos perderam o prazo. Auditado (`payments.card-token.cancel-purge`), como [scheduleCardTokenPurge].
     */
    fun cancelCardTokenPurge(owner: CardTokenOwner): Int
}

/** Id de um token de cartão para garantia (E20 do M7). */
@JvmInline
value class CardTokenId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): CardTokenId = CardTokenId(UuidV7.generate())
    }
}

/** O tipo do dono de um token de cartão, opaco para o `payments`: hoje só a reserva (H16 do M7; pode crescer). */
enum class CardTokenOwnerType {
    RESERVATION,
}

/** O dono de um token de cartão: o tipo e o id, que o `payments` não confere (quem chama já conferiu). */
data class CardTokenOwner(
    val type: CardTokenOwnerType,
    val id: UUID,
)

/**
 * A situação de um token de cartão (D1 da E20 do M7): ativo, removido pelo operador ou expurgado pela retenção (LGPD).
 * Só o ativo muda (`ACTIVE → REMOVED | PURGED`); removido e expurgado são finais e não têm mais o token nem o titular.
 */
enum class CardTokenStatus {
    ACTIVE,
    REMOVED,
    PURGED,
}

/**
 * Um token de cartão novo para garantia (D2 da E20 do M7; RNF-10: nunca o número do cartão nem o CVV, só o token que o
 * componente do provedor gerou, a bandeira, os 4 últimos dígitos, o titular e a validade). Montado só por [invoke],
 * que normaliza (bandeira em maiúsculas e o titular sem espaços nas pontas, com um só espaço entre as palavras) e
 * confere, **recusando o que parece um número de cartão** com `400 CARD_NUMBER_NOT_ACCEPTED` no campo, sem eco: o
 * token que, com `_`, `.` e `:` trocados por espaço, passa no [CardNumbers.looksLikeCardNumber] ou tem uma sequência
 * contígua de 13 ou mais dígitos (o PAN com o CVV ou a validade colados; a regra falha fechada no token); e o titular,
 * a bandeira ou os 4 últimos que passam nele. Depois, fora dos formatos — token
 * `^[A-Za-z0-9_.:-]{8,255}$`; bandeira `^[A-Z][A-Z ]{0,19}$`; 4 últimos exatos; titular de 1 a 100 letras, espaços e
 * `.'-` (qualquer dígito é recusado); mês de 1 a 12; ano de 2000 a 2099 —, `400 PAYMENT_CARD_TOKEN_INVALID` com o
 * campo. Se o cartão já venceu é conferido no registro, no fuso do hotel. O `toString` não mostra o token nem o
 * titular.
 */
@Suppress("LongParameterList") // os dados do token
data class NewCardToken private constructor(
    val owner: CardTokenOwner,
    val token: String,
    val brand: String,
    val last4: String,
    val holderName: String,
    val expiryMonth: Int,
    val expiryYear: Int,
) {
    init {
        refuseCardNumbers(token, brand, last4, holderName)
        checkFormats()
    }

    override fun toString(): String = "NewCardToken(owner=$owner, brand=$brand, last4=$last4)"

    private fun checkFormats() {
        ensure(
            "token",
            TOKEN.matches(token),
            "O token do provedor usa de 8 a 255 letras, dígitos, `_`, `.`, `:` ou `-`.",
        )
        ensure("brand", BRAND.matches(brand), "A bandeira usa só letras e espaços (até 20).")
        ensure("last4", LAST4.matches(last4), "Informe exatamente os 4 últimos dígitos.")
        ensure("holderName", HOLDER.matches(holderName), "O titular usa de 1 a 100 letras, espaços, `.`, `'` ou `-`.")
        ensure("expiryMonth", expiryMonth in MONTHS, "O mês da validade vai de 1 a 12.")
        ensure("expiryYear", expiryYear in YEARS, "O ano da validade vai de 2000 a 2099.")
    }

    companion object {
        private val TOKEN = Regex("^[A-Za-z0-9_.:-]{8,255}$")
        private val TOKEN_SEPARATORS = Regex("[_.:-]")

        /** 13 ou mais dígitos seguidos: um PAN, com ou sem o CVV ou a validade colados (falha fechada). */
        private val PAN_DIGIT_RUN = Regex("[0-9]{13,}")
        private val BRAND = Regex("^[A-Z][A-Z ]{0,19}$")
        private val LAST4 = Regex("^[0-9]{4}$")
        private val HOLDER = Regex("^[\\p{L} .'-]{1,100}$")
        private val SPACES = Regex("\\s+")
        private val MONTHS = 1..12
        private val YEARS = 2000..2099

        @Suppress("LongParameterList") // os dados do token
        operator fun invoke(
            owner: CardTokenOwner,
            token: String,
            brand: String,
            last4: String,
            holderName: String,
            expiryMonth: Int,
            expiryYear: Int,
        ): NewCardToken {
            // O texto como veio, antes da normalização: nenhum PAN passa por ela.
            refuseCardNumbers(token, brand, last4, holderName)
            return NewCardToken(
                owner,
                token,
                brand.trim().uppercase().replace(SPACES, " "),
                last4.trim(),
                Normalizer.normalize(holderName, Normalizer.Form.NFC).trim().replace(SPACES, " "),
                expiryMonth,
                expiryYear,
            )
        }

        /**
         * O token que parece um PAN com os separadores dele, ou com 13 ou mais dígitos seguidos depois de apagar todo
         * `-`, `_`, `.` e `:` (em qualquer quantidade, como em `4111__1111__1111__1111`); o PAN nos outros. Falha
         * fechada: `1234567_890123` (13 dígitos sem Luhn) também é recusado.
         */
        private fun refuseCardNumbers(
            token: String,
            brand: String,
            last4: String,
            holderName: String,
        ) {
            val squeezed = token.replace(TOKEN_SEPARATORS, "")
            if (CardNumbers.looksLikeCardNumber(token.replace(TOKEN_SEPARATORS, " ")) ||
                CardNumbers.looksLikeCardNumber(token) ||
                PAN_DIGIT_RUN.containsMatchIn(squeezed)
            ) {
                throw cardNumberNotAccepted("token")
            }
            mapOf("brand" to brand, "last4" to last4, "holderName" to holderName).forEach { (field, text) ->
                if (CardNumbers.looksLikeCardNumber(text)) throw cardNumberNotAccepted(field)
            }
        }

        private fun ensure(
            field: String,
            valid: Boolean,
            message: String,
        ) {
            if (!valid) throw cardTokenInvalid(field, message)
        }
    }
}

/**
 * Um token de cartão gravado (D2 da E20 do M7), **sem o token do provedor**: o dono, o provedor e o ambiente do
 * registro, a bandeira, os 4 últimos, o titular (só no `ACTIVE`; nulo depois da remoção ou do expurgo), a validade, a
 * situação, o prazo de expurgo pelo fim do dono ([purgeAfter]), a criação e o fim. O `toString` não mostra o titular.
 */
@Suppress("LongParameterList") // os dados do token
data class CardTokenView(
    val id: CardTokenId,
    val owner: CardTokenOwner,
    val provider: PaymentProviderCode,
    val environment: PaymentProviderEnvironment,
    val brand: String,
    val last4: String,
    val holderName: String?,
    val expiryMonth: Int,
    val expiryYear: Int,
    val status: CardTokenStatus,
    val purgeAfter: Instant?,
    val createdAt: Instant,
    val endedAt: Instant?,
) {
    override fun toString(): String = "CardTokenView(id=$id, owner=$owner, status=$status)"
}

/** `400 PAYMENT_CARD_TOKEN_INVALID` com o [field]. */
internal fun cardTokenInvalid(
    field: String,
    message: String,
): InvalidInputException =
    InvalidInputException(
        PaymentsErrorCodes.PAYMENT_CARD_TOKEN_INVALID,
        message,
        listOf(FieldViolation(field, PaymentsErrorCodes.PAYMENT_CARD_TOKEN_INVALID.value, message)),
    )

/** `400 CARD_NUMBER_NOT_ACCEPTED` no [field], sem eco do valor. */
private fun cardNumberNotAccepted(field: String): InvalidInputException {
    val message = "O valor parece um número de cartão, que o servidor não aceita."
    return InvalidInputException(
        ErrorCodes.CARD_NUMBER_NOT_ACCEPTED,
        message,
        listOf(FieldViolation(field, ErrorCodes.CARD_NUMBER_NOT_ACCEPTED.value, message)),
    )
}

/**
 * Como o cartão é passado: no terminal TEF do hotel, ou num terminal Smart POS pelo provedor do adquirente (E18 do M7;
 * a lista pode crescer).
 */
enum class CardMode {
    TEF,
    SMART_POS,
}

/** Id de uma pré-autorização de cartão (E19 do M7). */
@JvmInline
value class CardAuthorizationId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): CardAuthorizationId = CardAuthorizationId(UuidV7.generate())
    }
}

/**
 * A situação da pré-autorização: [PENDING] à espera do reporte do terminal, [AUTHORIZED] aprovada e dentro da validade,
 * [DECLINED] recusada, [EXPIRED] sem reporte na janela (ou aprovada e vencida), [CAPTURED] capturada e [RELEASED]
 * liberada.
 */
enum class CardAuthorizationStatus {
    PENDING,
    AUTHORIZED,
    DECLINED,
    EXPIRED,
    CAPTURED,
    RELEASED,
}

/**
 * Uma pré-autorização de cartão nova (E19 e E23 do M7): a finalidade e o destino opacos (o destino é também o da
 * captura), o valor de 0,01 a 1.000.000,00, o modo (TEF ou Smart POS) e a janela de 1 a 60 minutos ([expiresIn]; nula,
 * a padrão do modo: `zeny.payments.tef.intent-validity` ou `zeny.payments.smart-pos.intent-validity`). [terminal] é o
 * apelido do terminal Smart POS: obrigatório no Smart POS e proibido no TEF.
 */
data class CardAuthorizationRequest(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val mode: CardMode = CardMode.TEF,
    val expiresIn: Duration? = null,
    val terminal: String? = null,
)

/**
 * A pré-autorização Smart POS no terminal (E23 do M7), como a [TerminalOperationView] da venda: o apelido do terminal
 * ([terminal], nunca o id dele no adquirente), a situação do envio do pedido de início da order ([requestStatus]) e se
 * a pré-autorização está segura ([held]: a order achada não casa, ou a situação seguiu desconhecida, e ela espera a
 * conciliação). Quem a segura é a busca do pedido e a verificação pela consulta. [releaseStatus] é a situação do envio
 * do cancelamento da order pedido pela liberação ([PaymentsApi.releaseCardAuthorization], E26 do M7); nulo sem
 * liberação pedida, e só aparece com a pré-autorização `AUTHORIZED` ou `RELEASED`.
 */
data class CardAuthorizationTerminalView(
    val authorizationId: CardAuthorizationId,
    val terminal: String,
    val requestStatus: TerminalOperationRequestStatus,
    val held: Boolean,
    val releaseStatus: TerminalOperationRequestStatus? = null,
)

/**
 * A pré-autorização como está em "agora" ([status] já com a validade aplicada: a `AUTHORIZED` vencida sai `EXPIRED`).
 * O terminal, o NSU, a autorização, a bandeira e os 4 últimos são do reporte aprovado (o cliente precisa do NSU para
 * capturar). O `toString` não mostra o NSU nem a autorização.
 */
@Suppress("LongParameterList") // as colunas da pré-autorização
data class CardAuthorizationView(
    val id: CardAuthorizationId,
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val mode: CardMode,
    val status: CardAuthorizationStatus,
    val reportExpiresAt: Instant,
    val validUntil: Instant?,
    val terminalId: String?,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val capturedAmount: Money,
    val releasedAmount: Money,
    val captureIntentId: PaymentIntentId?,
) {
    override fun toString(): String = "CardAuthorizationView(id=$id, status=$status, amount=$amount)"
}

/** O tipo da transação de cartão: a venda e a captura de uma pré-autorização (E19 do M7). */
enum class CardTransactionKind {
    SALE,
    CAPTURE,
}

/**
 * De onde veio a transação: o reporte do cliente TEF ([CLIENT_REPORT]) ou a consulta ao provedor da venda no terminal
 * Smart POS ([PROVIDER], E18 do M7).
 */
enum class CardTransactionSource {
    CLIENT_REPORT,
    PROVIDER,
}

/** O resultado que o terminal deu à venda. */
enum class CardResult {
    APPROVED,
    DECLINED,
}

/**
 * O que o reporte fez, para o cliente decidir o que fazer no terminal: [RECORDED] a venda foi gravada e confirmou a
 * intenção; [DISCREPANCY] aprovada depois de a intenção já estar final, gravada para a conciliação sem pagamento;
 * [DECLINED] recusa (nada a confirmar).
 */
enum class CardReportOutcome {
    RECORDED,
    DISCREPANCY,
    DECLINED,
}

/**
 * Uma intenção de cartão nova: a finalidade e o destino opacos (como em [NewPaymentIntent]), o valor (positivo), o
 * modo e a validade de 1 a 60 minutos contada de agora ([expiresIn]; nula, a padrão do modo). O [terminal] é o apelido
 * do terminal (`zeny.payments.smart-pos.terminals`): obrigatório no Smart POS e proibido no TEF.
 */
data class CardIntentRequest(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val mode: CardMode = CardMode.TEF,
    val expiresIn: Duration? = null,
    val terminal: String? = null,
)

/** A intenção de cartão criada: o id, o valor, o modo, a situação e a validade. */
data class CardIntentView(
    val intentId: PaymentIntentId,
    val amount: Money,
    val mode: CardMode,
    val status: PaymentIntentStatus,
    val expiresAt: Instant,
)

/**
 * O resultado de uma venda de cartão reportado pelo terminal TEF (RNF-10: nunca o número do cartão nem o CVV; só o
 * terminal, o adquirente, o NSU, a autorização, a bandeira, os 4 últimos dígitos, o valor e o resultado). Montado só
 * por [invoke], que normaliza (sem espaços nas pontas; maiúsculas no terminal, no adquirente, no NSU, na autorização,
 * na bandeira e no código de recusa; vazio vira nulo) e confere os formatos, **recusando o texto que parece um número
 * de cartão** ([CardNumbers.looksLikeCardNumber], a defesa no domínio da guarda da E21):
 * `400 CARD_NUMBER_NOT_ACCEPTED`. Fora dos formatos (os do M3: NSU e autorização com até 20 letras e dígitos e no
 * máximo 12 dígitos; bandeira só de letras e espaços, até 20; 4 últimos exatos; terminal `[A-Z0-9_-]{1,32}`;
 * adquirente `[A-Z0-9_]{1,30}`; código de recusa `[0-9A-Z]{1,6}`), o aprovado sem NSU ou com código de recusa, ou
 * valor não positivo:
 * `400 PAYMENT_INTENT_INVALID` com o campo. O `toString` não mostra o NSU nem a autorização.
 */
@Suppress("LongParameterList") // os dados do reporte do terminal
data class CardReport private constructor(
    val terminalId: String,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val amount: Money,
    val approved: Boolean,
    val declineCode: String?,
) {
    override fun toString(): String = "CardReport(terminalId=$terminalId, approved=$approved)"

    companion object {
        private const val MAX_REFERENCE_DIGITS = 12
        private val TERMINAL = Regex("^[A-Z0-9_-]{1,32}$")
        private val ACQUIRER = Regex("^[A-Z0-9_]{1,30}$")
        private val REFERENCE = Regex("^[A-Z0-9]{1,20}$")
        private val BRAND = Regex("^[A-Z][A-Z ]{0,19}$")
        private val LAST4 = Regex("^[0-9]{4}$")
        private val DECLINE_CODE = Regex("^[0-9A-Z]{1,6}$")

        @Suppress("LongParameterList", "CyclomaticComplexMethod") // um campo, uma conferência
        operator fun invoke(
            terminalId: String,
            acquirer: String? = null,
            nsu: String? = null,
            authorizationCode: String? = null,
            brand: String? = null,
            last4: String? = null,
            amount: Money,
            approved: Boolean,
            declineCode: String? = null,
        ): CardReport {
            val texts =
                mapOf(
                    "terminalId" to terminalId,
                    "acquirer" to acquirer,
                    "nsu" to nsu,
                    "authorizationCode" to authorizationCode,
                    "brand" to brand,
                    "last4" to last4,
                    "declineCode" to declineCode,
                )
            texts.forEach { (field, text) ->
                if (text != null && (CardNumbers.looksLikeCardNumber(text) || longDigitRun(field, text))) {
                    throw notAccepted(field)
                }
            }
            val report =
                CardReport(
                    terminalId.trim().uppercase(),
                    normalized(acquirer),
                    normalized(nsu),
                    normalized(authorizationCode),
                    normalized(brand)?.replace(Regex(" +"), " "),
                    normalized(last4),
                    amount,
                    approved,
                    normalized(declineCode),
                )
            report.checkFormats()
            return report
        }

        /**
         * Mais de 12 dígitos no total (qualquer separador) no terminal e no adquirente: a regra do M3 para o NSU; um
         * PAN, com ou sem o CVV colado, `_` ou `-` entre os grupos, não é gravado.
         */
        private fun longDigitRun(
            field: String,
            text: String,
        ): Boolean = (field == "terminalId" || field == "acquirer") && text.count(Char::isDigit) > MAX_REFERENCE_DIGITS

        private fun normalized(value: String?): String? = value?.trim()?.uppercase()?.ifEmpty { null }

        private fun CardReport.checkFormats() {
            ensure("terminalId", TERMINAL.matches(terminalId), "O terminal usa até 32 letras, dígitos, `_` ou `-`.")
            ensure(
                "acquirer",
                acquirer == null || ACQUIRER.matches(acquirer),
                "O adquirente usa letras, dígitos e `_`.",
            )
            ensure("nsu", isReference(nsu), "O NSU aceita até 20 letras e dígitos, com no máximo 12 dígitos.")
            ensure(
                "authorizationCode",
                isReference(authorizationCode),
                "A autorização aceita até 20 letras e dígitos, com no máximo 12 dígitos.",
            )
            ensure("brand", brand == null || BRAND.matches(brand), "A bandeira usa só letras e espaços (até 20).")
            ensure("last4", last4 == null || LAST4.matches(last4), "Informe exatamente os 4 últimos dígitos.")
            ensure("amount", amount.isPositive(), "O valor da venda precisa ser positivo.")
            ensure(
                "declineCode",
                declineCode == null || DECLINE_CODE.matches(declineCode),
                "O código de recusa usa até 6 letras e dígitos.",
            )
            ensure("nsu", !approved || nsu != null, "A venda aprovada informa o NSU.")
            ensure("declineCode", !approved || declineCode == null, "A venda aprovada não tem código de recusa.")
        }

        private fun isReference(value: String?): Boolean =
            value == null || (REFERENCE.matches(value) && value.count(Char::isDigit) <= MAX_REFERENCE_DIGITS)

        private fun ensure(
            field: String,
            valid: Boolean,
            message: String,
        ) {
            if (!valid) {
                throw InvalidInputException(
                    PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                    message,
                    listOf(FieldViolation(field, PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
                )
            }
        }

        private fun notAccepted(field: String): InvalidInputException {
            val message = "O valor parece um número de cartão, que o servidor não aceita."
            return InvalidInputException(
                ErrorCodes.CARD_NUMBER_NOT_ACCEPTED,
                message,
                listOf(FieldViolation(field, ErrorCodes.CARD_NUMBER_NOT_ACCEPTED.value, message)),
            )
        }
    }
}

/**
 * Uma transação de cartão gravada (D2 da E03 do M7): o terminal (no Smart POS, o apelido), o adquirente (no Smart POS,
 * o código do provedor), o NSU e a autorização (só quando o terminal os deu; o Smart POS não tem NSU), a bandeira, os 4
 * últimos dígitos, o valor, o resultado, o que o reporte ou a verificação fez ([outcome]), o código de recusa e, no
 * Smart POS, o id do pagamento no adquirente ([providerPaymentId], E18 do M7). O `toString` não mostra o NSU, a
 * autorização nem o id do pagamento.
 */
data class CardTransactionView(
    val id: UUID,
    val intentId: PaymentIntentId,
    val mode: CardMode,
    val kind: CardTransactionKind,
    val source: CardTransactionSource,
    val terminalId: String,
    val acquirer: String?,
    val nsu: String?,
    val authorizationCode: String?,
    val brand: String?,
    val last4: String?,
    val amount: Money,
    val result: CardResult,
    val outcome: CardReportOutcome,
    val declineCode: String?,
    val reportedAt: Instant,
    val providerPaymentId: String? = null,
    val reconciledAt: Instant? = null,
) {
    override fun toString(): String = "CardTransactionView(id=$id, intentId=$intentId, outcome=$outcome)"
}

/**
 * Se o `payments` devolve o recebimento de uma intenção pelo provedor dela ([PaymentsApi.refundSupport]); cresce com os
 * provedores que devolvem (o cartão Smart POS desde a E24; o TEF, na E25).
 */
enum class RefundSupport {
    /** Devolve, e o provedor tem conexão agora. */
    SUPPORTED,

    /** O provedor não devolve este recebimento. */
    NOT_SUPPORTED,

    /** Devolveria, mas o provedor está desligado ou sem credencial. */
    PROVIDER_NOT_CONFIGURED,
}

/** A situação de uma devolução: pedida ao provedor, confirmada por ele ou recusada (as duas últimas são finais). */
enum class RefundStatus {
    REQUESTED,
    SUCCEEDED,
    FAILED,
}

/** A situação do envio da devolução ao provedor: pendente (ou repetindo), enviada, recusada ou encerrada à mão. */
enum class RefundRequestStatus {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,

    /** O estorno TEF (E25 do M7), que nada envia: o terminal reporta o resultado. */
    CLIENT_REPORT,
}

/**
 * Uma devolução de um Pix recebido, de uma venda Smart POS ou de um cartão TEF: a devolução, a intenção, o valor, a
 * situação dela ([status]) e a do envio ao
 * provedor ([requestStatus]), o código estável da recusa ([failureCode], só na recusada), o instante do pedido e o da
 * confirmação ou da recusa ([settledAt]) e, no estorno TEF, o prazo do reporte do terminal ([expiresAt]; nulo nas
 * outras). Sem a referência enviada ao provedor.
 */
data class RefundView(
    val refundId: UUID,
    val intentId: PaymentIntentId,
    val amount: Money,
    val status: RefundStatus,
    val requestStatus: RefundRequestStatus,
    val failureCode: String?,
    val requestedAt: Instant,
    val settledAt: Instant?,
    val expiresAt: Instant? = null,
)

/**
 * Uma cobrança Pix nova: a finalidade e o destino opacos (como em [NewPaymentIntent]), o valor (positivo) e a validade
 * contada de agora, de 1 minuto a 7 dias.
 */
data class PixChargeRequest(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val expiresIn: Duration,
)

/** A situação do envio da cobrança ao provedor: pendente (ou repetindo), enviada, recusada ou encerrada à mão. */
enum class PixChargeRequestStatus {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,
}

/**
 * Uma cobrança Pix: a intenção, o `txid`, o valor, a validade, o "copia e cola" (o conteúdo do QR, depois que o
 * provedor criou a cobrança), a situação da intenção ([status]) e a do envio ao provedor ([requestStatus]). [held]: a
 * intenção ainda `PENDING` está segurada por uma divergência de confirmação (o dinheiro chegou, mas não a confirma, à
 * espera da conciliação): mostrar o QR de novo convidaria a um segundo pagamento. Só mostre o QR com a intenção ainda
 * `PENDING` e não [held]. [held] não tem valor padrão (E33 do M7): toda leitura o calcula, para nenhuma cobrança
 * segurada sair com o QR por esquecimento. O `toString` não mostra o copia-e-cola.
 */
data class PixChargeView(
    val intentId: PaymentIntentId,
    val txid: String,
    val amount: Money,
    val expiresAt: Instant,
    val copyAndPaste: String?,
    val status: PaymentIntentStatus,
    val requestStatus: PixChargeRequestStatus,
    val held: Boolean,
) {
    override fun toString(): String =
        "PixChargeView(intentId=$intentId, status=$status, requestStatus=$requestStatus, held=$held, " +
            "hasCopyAndPaste=${copyAndPaste != null})"
}

/** A situação do envio da operação ao terminal: pendente (ou repetindo), enviada, recusada ou encerrada à mão. */
enum class TerminalOperationRequestStatus {
    PENDING,
    SENT,
    FAILED,
    DISMISSED,
}

/**
 * A operação de terminal de uma intenção Smart POS (D2 da E18 do M7): o apelido do terminal ([terminal], nunca o id
 * dele no adquirente), a situação do envio da order ([requestStatus]) e se a intenção está segura ([held]: a
 * verificação achou a order divergente ou desconhecida e a intenção espera a conciliação; mostrar a cobrança de novo
 * convidaria a um segundo pagamento). Quem a segura é a verificação pela consulta (D5 da E18 do M7).
 */
data class TerminalOperationView(
    val intentId: PaymentIntentId,
    val terminal: String,
    val requestStatus: TerminalOperationRequestStatus,
    val held: Boolean = false,
)

/** Um terminal Smart POS configurado (D5 da E22 do M7): o apelido ([terminal]), nunca o id dele no adquirente. */
data class CardTerminalView(
    val terminal: String,
)

/** Id de uma intenção de pagamento. */
@JvmInline
value class PaymentIntentId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): PaymentIntentId = PaymentIntentId(UuidV7.generate())
    }
}

/**
 * Código de um provedor de pagamento (porta `PaymentProvider`, um adaptador por provedor; RF-PAG-06): maiúsculas,
 * dígitos e `_`, até 30. No M3 só existe o [MANUAL]; o M7 acrescenta os do PSP Pix e do adquirente.
 */
@JvmInline
value class PaymentProviderCode(
    val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "Código de provedor fora do formato: $value" }
    }

    override fun toString(): String = value

    companion object {
        private val PATTERN = Regex("^[A-Z][A-Z0-9_]{0,29}$")

        /** Registro manual (RF-PAG-03): confirma na hora, com a referência informada por quem opera. */
        val MANUAL = PaymentProviderCode("MANUAL")

        /**
         * Cartão no terminal TEF do hotel (M7 E03): provedor próprio e **não integrado** (sem credencial nem pedido ao
         * provedor); o resultado vem do reporte do cliente ([PaymentsApi.reportCardResult]).
         */
        val TEF = PaymentProviderCode("TEF")
    }
}

/**
 * A finalidade da intenção, opaca para o `payments`: `<módulo>.<nome-kebab>` (`billing.folio-payment`,
 * `billing.folio-deposit`). Quem inicia a intenção a define e a lê de volta no evento.
 */
@JvmInline
value class PaymentPurpose(
    val value: String,
) {
    init {
        require(OPAQUE_CODE.matches(value)) { "Finalidade fora do formato: $value" }
    }

    override fun toString(): String = value
}

/** O destino do pagamento, opaco para o `payments`: o tipo (`<módulo>.<nome-kebab>`, como `billing.folio`) e o id. */
data class PaymentTarget(
    val type: String,
    val id: UUID,
) {
    init {
        require(OPAQUE_CODE.matches(type)) { "Tipo de destino fora do formato: $type" }
    }
}

private val OPAQUE_CODE = Regex("^[a-z][a-z0-9]*\\.[a-z][a-z0-9-]*$")

/**
 * Situação de uma intenção (D1 da E01 do M7): pendente no provedor, confirmada, recusada ou vencida sem pagamento. Só a
 * pendente muda (`PENDING → SUCCEEDED | FAILED | EXPIRED`); as outras três são finais. A devolução não muda a situação:
 * "devolvida parcial ou total" sai de [PaymentIntentSummary.refundedAmount].
 */
enum class PaymentIntentStatus {
    PENDING,
    SUCCEEDED,
    FAILED,
    EXPIRED,
}

/**
 * Uma intenção nova: a finalidade, o destino, o valor (positivo) e o provedor. [reference] é o identificador que quem
 * opera informou no registro manual (NSU, autorização ou o identificador do Pix), opcional; nunca dado de cartão.
 * [expiresAt] é a validade escolhida por quem cria a intenção (a de uma cobrança Pix, por exemplo), nunca a do
 * provedor: depois dela a intenção pendente pode vencer (`EXPIRED`). Nula no `MANUAL`, que confirma na hora.
 */
data class NewPaymentIntent(
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val provider: PaymentProviderCode,
    val reference: String? = null,
    val expiresAt: Instant? = null,
)

/**
 * Uma intenção de pagamento. [providerReference] é a referência que o provedor devolveu (no manual, a informada).
 * [refundedAmount] é a soma das devoluções confirmadas (zero se nenhuma): igual a [amount], a intenção está devolvida
 * por inteiro; entre zero e [amount], em parte.
 */
data class PaymentIntentSummary(
    val id: PaymentIntentId,
    val purpose: PaymentPurpose,
    val target: PaymentTarget,
    val amount: Money,
    val provider: PaymentProviderCode,
    val status: PaymentIntentStatus,
    val providerReference: String?,
    val createdAt: Instant,
    val succeededAt: Instant?,
    val expiresAt: Instant?,
    val refundedAmount: Money,
)
