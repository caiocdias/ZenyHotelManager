package com.zeny.hotel.billing

import com.zeny.hotel.guests.CompanyId
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.DocumentNumber
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.Percent
import com.zeny.hotel.shared.TypedId
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * API pública do `billing` para os módulos de cima (reservas no M4, recepção no M5, PDV no M8…): abrir contas e
 * lançar nelas, e ler códigos e contas. **Não confere permissão** (quem chama já se autorizou); as escritas são
 * auditadas (`billing.folio.open`, `billing.posting.create`) em nome do ator da requisição corrente, ou do sistema
 * fora de uma requisição. Estorno e ajuste não estão aqui: são ações sensíveis de quem opera, pela API HTTP. Desde a
 * E07, também o turno de caixa aberto do usuário ([requireOpenShift]), que os recebimentos exigem, e, desde a E09, as
 * cauções a vencer ([cardPreAuthorizationsExpiring]); desde o M4 E09, o total líquido de depósitos de uma conta
 * ([netDeposits]); desde o M5 E02, o registro da caução do check-in ([registerCardPreAuthorization]); e, desde o M5
 * E04, o lançamento idempotente pela chave de origem ([NewPosting.sourceReference]), a leitura das cauções em aberto
 * ([unsettledCardPreAuthorizations]) e a liberação delas ([releaseCardPreAuthorization]). Desde o M7 E27, a caução
 * integrada do check-in e do walk-in: o pedido de caução por cartão ([requestCardAuthorization]), a caução Pix
 * ([requestPixDeposit]) e o envio deles ao provedor depois da transação ([sendDeposit]); e o acerto da caução antes do
 * check-out: se há caução a capturar ([hasCapturableDeposits]), o acerto de cada conta ([settleFolioDeposits]) e o
 * envio dele depois da transação ([sendFolioDepositSettlement]); quem chama confere, além da sua, a permissão que o
 * recurso do `billing` exige (`billing.payments.receive`).
 */
@Suppress("TooManyFunctions") // a API pública inteira do módulo para os de cima
interface BillingApi {
    /** O código de lançamento, ativo ou não; `null` se não existe. */
    fun transactionCode(id: TransactionCodeId): TransactionCodeSummary?

    /** O código pré-carregado da [key] (sempre existe; o gestor pode tê-lo renomeado ou desativado). */
    fun transactionCode(key: TransactionCodeKey): TransactionCodeSummary

    /** A conta com o saldo; `null` se não existe. */
    fun folio(id: FolioId): FolioSummary?

    /** As contas do dono (todas, abertas e encerradas), da mais antiga para a mais nova, com o saldo. */
    fun foliosOf(owner: FolioOwner): List<FolioSummary>

    /**
     * O saldo do dono (M3 E10, RN-06): as contas dele (todas, abertas e encerradas, da mais antiga para a mais nova)
     * com o saldo de cada uma e o total. [OwnerBalance.settled] diz se **todas** têm saldo zero, a condição do
     * check-out (M5): uma conta devedora e outra credora que se anulam no total não estão quitadas (transfira antes).
     * Não confere permissão.
     */
    fun balanceOf(owner: FolioOwner): OwnerBalance

    /**
     * Encerra a conta (RF-CTA-11, M3 E10), como `POST /api/v1/folios/{id}/close`: travada, só com saldo zero
     * (`409 FOLIO_BALANCE_NOT_ZERO`) e sem caução ativa ou parcialmente capturada ainda não vencida
     * (`409 FOLIO_HAS_ACTIVE_PRE_AUTHORIZATION`); já encerrada `409 FOLIO_CLOSED`; inexistente `404 FOLIO_NOT_FOUND`.
     * Auditada (`billing.folio.close`) em nome do ator corrente ou do sistema; não confere permissão. A reabertura não
     * está aqui: é ação sensível de quem opera, pela API HTTP.
     */
    fun closeFolio(id: FolioId): FolioSummary

    /**
     * Abre uma conta para o dono, na data operacional (RN-01), com número legível `C-<ano>-<sequência>`. Dono
     * `COMPANY` e pagador são conferidos pela `GuestsApi`: empresa inexistente `400 UNKNOWN_COMPANY`, desativada
     * `422 COMPANY_INACTIVE`. Limite de crédito negativo: `400 BILLING_DATA_INVALID`.
     */
    fun openFolio(folio: NewFolio): FolioSummary

    /**
     * Lança na conta (RF-CTA-02) na data operacional corrente do hotel (RN-01): valor = quantidade × valor unitário,
     * arredondado pela regra de `Money` (RN-02), negativo num código `CREDIT`. Conta inexistente
     * `404 FOLIO_NOT_FOUND`, encerrada `409 FOLIO_CLOSED`; código inexistente `400 UNKNOWN_TRANSACTION_CODE`,
     * desativado `422 TRANSACTION_CODE_INACTIVE`; quantidade, valor ou descrição fora da faixa
     * `400 POSTING_INVALID`. O lançamento nunca muda depois (RN-03).
     *
     * **Roteamento** (RF-CTA-04, M3 E05): uma regra vigente na data operacional da conta pedida (por código, que
     * prevalece, ou por grupo de receita) desvia o lançamento para a conta de destino, seguindo a cadeia até a conta
     * sem regra aplicável; o lançamento devolvido fica na conta final ([PostingSummary.folioId]) com a origem em
     * [PostingSummary.routedFromFolioId] e a regra em [PostingSummary.routingRuleId]. Destino encerrado:
     * `409 ROUTING_TARGET_CLOSED`.
     *
     * **Taxa de serviço** (RF-CTA-14, M3 E06): num código com `serviceChargeApplies`, lança junto, à parte, a taxa no
     * código `TX-SERVICO`, na conta final do item (sem rotear de novo), vinculada a ele, com o percentual informado
     * ([NewPosting.serviceChargeRate]), senão o do código, senão o padrão do hotel, arredondado pela regra de `Money`
     * (nada se arredondar a zero); devolvida em [PostingSummary.serviceCharge]. Código `TX-SERVICO` desativado recusa
     * o item (`422 TRANSACTION_CODE_INACTIVE`), salvo com a taxa zero (percentual zero ou valor que arredonda a zero).
     *
     * **Idempotência** (M5 E04, H14): com [NewPosting.sourceReference], uma chave já lançada devolve o lançamento
     * existente, com a taxa de serviço dele, sem gravar nem auditar nada, mesmo com a conta encerrada; a busca roda
     * sob a trava da conta pedida. A chave leva só ids, datas e o tipo da cobrança. O fechamento do dia (M6) deve usar
     * a mesma chave do check-out, `reservations.reservation:<id>:<data>:room` ou `…:package:<packageId>`, separar da
     * hospedagem os pacotes inclusos e lançar estes sem taxa de serviço (`serviceChargeRate` zero), como o check-out.
     */
    fun post(
        folioId: FolioId,
        posting: NewPosting,
    ): PostingSummary

    /**
     * O turno de caixa aberto do [user] (RF-CTA-10, H13 do M3, M3 E07): todo recebimento, devolução ou captura (os
     * pagamentos da E08, o PDV no M8) passa por aqui, no turno aberto do próprio usuário, sem informá-lo na
     * requisição. Sem turno aberto: `422 CASHIER_SHIFT_REQUIRED`. Trava a linha do turno (`SELECT … FOR UPDATE`) até
     * o fim da transação de quem chama: um fechamento simultâneo espera o recebimento terminar, e o turno devolvido
     * continua aberto até o commit. Chame **dentro** da transação de escrita do caso de uso (fora dela, ou numa só de
     * leitura, `IllegalStateException`) e trave o turno antes da conta (a ordem das travas evita deadlock). Não confere
     * permissão (quem chama já se autorizou) e não grava nada.
     */
    fun requireOpenShift(user: UserId): CashierShiftSummary

    /** O turno de caixa, aberto ou fechado; `null` se não existe. */
    fun cashierShift(id: CashierShiftId): CashierShiftSummary?

    /**
     * Registra na conta a caução [preAuthorization] feita numa maquininha não integrada (RF-CTA-08 no recorte manual;
     * M5 E02, H12: a caução opcional do check-in), na transação de quem chama, auditada
     * `billing.card-pre-authorization.register` em nome do ator corrente, com as mesmas regras de
     * `POST /api/v1/folios/{folioId}/card-pre-authorizations`, **menos a permissão** (quem chama já se autorizou): a
     * conta travada e aberta (inexistente `404 FOLIO_NOT_FOUND`, encerrada `409 FOLIO_CLOSED`); valor de 0,01 a
     * 1.000.000,00, validade depois de agora e até 90 dias, autorização obrigatória e os dados da maquininha sem número
     * de cartão (`400 PRE_AUTHORIZATION_INVALID` com o campo). **Não muda o saldo** nem a versão da conta e não exige
     * turno de caixa (só a captura, que é pagamento, exige). Precisa de um usuário autenticado (registra quem fez).
     */
    fun registerCardPreAuthorization(
        folioId: FolioId,
        preAuthorization: NewCardPreAuthorization,
    ): CardPreAuthorizationSummary

    /**
     * As cauções da conta [folioId] ainda não encerradas (nem capturadas por inteiro nem liberadas), por id, com a
     * situação calculada agora (`EXPIRED` as já vencidas; M5 E04, H12): o check-out do `frontdesk` lista para liberar
     * todas antes de encerrar a conta. Conta inexistente, lista vazia. Lido sem trava e sem conferir permissão.
     */
    fun unsettledCardPreAuthorizations(folioId: FolioId): List<CardPreAuthorizationSummary>

    /**
     * Libera a sobra da caução [id] da conta [folioId] e a encerra (M5 E04, H12: o check-out do `frontdesk`), na
     * transação de quem chama, auditada `billing.card-pre-authorization.release` em nome do ator corrente, com as
     * mesmas regras de `POST /api/v1/folios/{folioId}/card-pre-authorizations/{id}/release`, **menos a permissão**
     * (quem chama já se autorizou): trava a conta e depois a caução; vale com a conta encerrada e depois da validade;
     * caução já encerrada `409 PRE_AUTHORIZATION_SETTLED`; de outra conta ou inexistente `404
     * PRE_AUTHORIZATION_NOT_FOUND`. Não exige turno de caixa. Precisa de um usuário autenticado (registra quem fez).
     */
    fun releaseCardPreAuthorization(
        folioId: FolioId,
        id: CardPreAuthorizationId,
    ): CardPreAuthorizationSummary

    /**
     * As cauções ainda não encerradas (nem capturadas por inteiro nem liberadas) com a validade em [from] (inclusive) a
     * [to] (exclusive), em ordem de validade, com a situação calculada agora (`EXPIRED` as já vencidas; M3 E09): para o
     * fechamento do dia (M6) listar e a renovação (M7). Até 1000. Não confere permissão.
     */
    fun cardPreAuthorizationsExpiring(
        from: Instant,
        to: Instant,
    ): List<CardPreAuthorizationSummary>

    /**
     * As cauções por cartão integradas perto do vencimento, para o fechamento do dia (M7 E28, D3 b e c): a `AUTHORIZED`
     * com a validade em [from] (inclusive) a [to] (exclusive) e a Smart POS já vencida que ainda segura valor (a order
     * reserva o valor até ser cancelada), ambas sem liberação pedida no terminal ([CardAuthorizationRequestStatus.EXPIRED]
     * na vencida). Nunca a TEF vencida (o emissor já liberou), a `PENDING`, `CAPTURED`, `RELEASED` ou `DECLINED`, nem a
     * pré-autorização que não é de um pedido de caução. Em ordem de validade e id, até 1000. Não confere permissão.
     */
    fun cardAuthorizationRequestsExpiring(
        from: Instant,
        to: Instant,
    ): List<IntegratedDepositExpiry>

    /**
     * O total líquido dos depósitos da conta (H13 do M4, M4 E09): os recebimentos marcados como depósito
     * (`deposit: true`) menos os reembolsos deles, nunca as capturas de caução nem os pagamentos comuns. Zero sem
     * depósito (ou com a conta inexistente). Lido sem trava e sem conferir permissão: a confirmação da pré-reserva (o
     * `reservations`) confere o depósito exigido pela política de garantia por aqui, sem ler o schema `billing`.
     */
    fun netDeposits(folioId: FolioId): Money

    /** O mesmo de [netDeposits] para várias contas de uma vez (todas no mapa, zero as sem depósito). */
    fun netDeposits(folioIds: Collection<FolioId>): Map<FolioId, Money>

    /**
     * Pede a caução por cartão integrada de [amount] na conta [folioId] (M7 E27, D1: a caução do check-in e do
     * walk-in), na transação de quem chama, auditada `billing.card-authorization-request.create`, com as regras de
     * `POST /api/v1/folios/{folioId}/card-authorization-requests` **menos a permissão** (quem chama já conferiu
     * `billing.payments.receive`): a conta travada e aberta (`404 FOLIO_NOT_FOUND`, `409 FOLIO_CLOSED`), sem turno de
     * caixa; o [terminal] obrigatório no Smart POS e proibido no TEF (`400 VALIDATION_FAILED` em `card.terminal`), o
     * apelido desconhecido `400 CARD_TERMINAL_UNKNOWN` em `card.terminal`; a janela [expiresInMinutes] de 1 a 60
     * (padrão a do modo). Nada sai para o provedor aqui: a order do Smart POS sai em [sendDeposit], depois que a
     * transação de quem chama retorna.
     */
    fun requestCardAuthorization(
        folioId: FolioId,
        amount: Money,
        card: CardMode,
        terminal: String?,
        expiresInMinutes: Int?,
    ): IntegratedDepositSummary

    /**
     * Pede a caução Pix de [amount] na conta [folioId] (M7 E27, D1): um pedido de recebimento Pix comum, sem a marca
     * de sinal (`deposit = false`), na transação de quem chama, auditado `billing.receipt-request.request`, com as
     * regras de `POST /api/v1/folios/{folioId}/receipt-requests` **menos a permissão**: o turno aberto do usuário
     * corrente travado antes da conta (`422 CASHIER_SHIFT_REQUIRED`), a conta travada e aberta; a cobrança válida por
     * [expiresInMinutes] (padrão 30). Nada sai para o provedor aqui: a cobrança sai em [sendDeposit].
     */
    fun requestPixDeposit(
        folioId: FolioId,
        amount: Money,
        expiresInMinutes: Int?,
    ): ReceiptRequestId

    /**
     * Envia ao provedor a caução pedida (M7 E27, D1): a order do Smart POS do pedido de caução
     * [cardAuthorizationRequestId] (o TEF não tem nada a enviar) e a cobrança Pix do pedido de recebimento
     * [receiptRequestId]. **Sem transação**: chame depois que a transação do pedido retornar, nunca dentro dela nem num
     * `afterCommit` (ARCHITECTURE §12). **Nunca lança**: o envio que falha fica pendente (o job do `payments` repete)
     * e vai ao log só com a classe da exceção.
     */
    fun sendDeposit(
        cardAuthorizationRequestId: CardAuthorizationRequestId?,
        receiptRequestId: ReceiptRequestId?,
    )

    /**
     * Se alguma das contas [folioIds] tem caução por cartão integrada `AUTHORIZED` ou ainda `PENDING` (M7 E27, D2): o
     * acerto que pode capturar exige o turno aberto de quem acerta, travado antes de qualquer lançamento (a pendente
     * pode ser aprovada até o acerto travar a conta, e o turno nunca é travado depois da conta). Leitura sem trava.
     */
    fun hasCapturableDeposits(folioIds: Collection<FolioId>): Boolean

    /**
     * Acerta a caução por cartão da conta [folioId] antes do check-out (M7 E27, D2 e D3), na transação de escrita de
     * quem chama, que já travou o turno se há caução a capturar ([requireOpenShift]). **Trava a conta** e, com ela
     * travada: caução integrada `PENDING`, captura com a cobrança ainda pendente ou com o recebimento "a alocar", ou
     * liberação Smart POS pedida e não concluída (inclusive com o envio `FAILED`/`DISMISSED`, até o retry ou a
     * conciliação) → `409 DEPOSIT_SETTLEMENT_IN_PROGRESS` ([DepositSettlementInProgressException], com os ids) e
     * nada muda; senão, com o saldo lido sob a trava, captura
     * das cauções `AUTHORIZED`, por id crescente, só o devido (limitado ao ainda pré-autorizado; a sobra de uma
     * captura parcial o `payments` libera), como `POST …/card-authorization-requests/{id}/capture`, e libera as que
     * sobram e ainda seguram valor (Smart POS como `…/release`; TEF só listada,
     * [DepositReleaseAction.TERMINAL_RELEASE]). Também seguram o acerto todo pedido de recebimento da conta (Pix,
     * cartão TEF ou Smart POS) com a cobrança pendente ou "a alocar" e o pedido de reembolso `AWAITING_REFUND` ou
     * `UNALLOCATED`. Na conta credora, o excedente é sugerido de volta pelos recebimentos Pix integrados, do mais
     * antigo ao mais novo, até o
     * reembolsável de cada um ([FolioDepositSettlement.refundSuggestions]); **nenhum reembolso é pedido aqui** (o
     * cliente pede cada sugestão por `POST /folios/{folioId}/refund-requests`, com a aprovação dele).
     * O devido que as cauções não cobrem (ou o crédito que os Pix não cobrem) volta em
     * [FolioDepositSettlement.remaining]. Nada sai para o provedor aqui: o envio é de [sendFolioDepositSettlement].
     * Conta inexistente `404 FOLIO_NOT_FOUND`.
     */
    fun settleFolioDeposits(folioId: FolioId): FolioDepositSettlement

    /**
     * Envia ao terminal as capturas e as liberações Smart POS do acerto [settlement] (M7 E27, D2). **Sem transação**:
     * chame depois que a transação do acerto retornar, nunca dentro dela nem num `afterCommit` (ARCHITECTURE §12).
     * **Nunca lança**: o envio que falha fica pendente (o job do `payments` repete) e vai ao log só com a classe.
     */
    fun sendFolioDepositSettlement(settlement: FolioDepositSettlement)

    /**
     * O que ainda resta do lançamento gravado com a chave de origem [sourceReference] (M7 E27, D4): o original mais os
     * estornos e os ajustes dele (zero depois do estorno), como o estorno e o ajuste o calculam; nulo sem lançamento
     * com a chave. O `frontdesk` confere por aqui o late check-out já lançado pelo acerto. Leitura sem trava.
     */
    fun lateCheckOutRemaining(sourceReference: String): Money?
}

/**
 * Um pedido de caução por cartão integrada lido pela [BillingApi] (M7 E27): o pedido, a conta, o modo, a situação lida
 * do `payments` e o valor pedido. Sem NSU, autorização nem dado do cartão.
 */
data class IntegratedDepositSummary(
    val id: CardAuthorizationRequestId,
    val folioId: FolioId,
    val mode: CardMode,
    val status: CardAuthorizationRequestStatus,
    val amount: Money,
)

/**
 * Uma caução por cartão integrada perto do vencimento ([BillingApi.cardAuthorizationRequestsExpiring], M7 E28): o
 * pedido, a conta, o modo, a situação lida ([CardAuthorizationRequestStatus.AUTHORIZED] a vencer ou
 * [CardAuthorizationRequestStatus.EXPIRED], a Smart POS vencida que segura valor) e a validade. Sem NSU, autorização,
 * bandeira, 4 últimos dígitos nem terminal.
 */
data class IntegratedDepositExpiry(
    val id: CardAuthorizationRequestId,
    val folioId: FolioId,
    val mode: CardMode,
    val status: CardAuthorizationRequestStatus,
    val validUntil: Instant,
)

/**
 * Como a caução que sobra é liberada no acerto (M7 E27, D2; a lista pode crescer): [SERVER_RELEASE], pelo servidor
 * (Smart POS: o cancelamento da order sai depois da transação); [TERMINAL_RELEASE], no terminal TEF (o cliente libera e
 * reporta em `…/card-authorization-requests/{id}/release-result`).
 */
enum class DepositReleaseAction {
    SERVER_RELEASE,
    TERMINAL_RELEASE,
}

/** Uma captura pedida pelo acerto: [amount] da caução, no pedido de recebimento [receiptRequestId]. */
data class DepositCapture(
    val cardAuthorizationRequestId: CardAuthorizationRequestId,
    val receiptRequestId: ReceiptRequestId,
    val mode: CardMode,
    val amount: Money,
)

/** Uma caução liberada pelo acerto (ou, no TEF, a liberar no terminal). */
data class DepositRelease(
    val cardAuthorizationRequestId: CardAuthorizationRequestId,
    val mode: CardMode,
    val action: DepositReleaseAction,
)

/** Uma devolução sugerida pelo acerto da conta credora: [amount] do recebimento [paymentId] (M7 E27, D5). */
data class DepositRefundSuggestion(
    val paymentId: PaymentId,
    val amount: Money,
)

/**
 * O acerto da caução de uma conta (M7 E27, D2 e D5): o saldo lido com a conta travada, as capturas e as liberações
 * pedidas, as devoluções sugeridas do excedente pelos recebimentos Pix integrados (o cliente as pede pela E17) e o que
 * sobra ([remaining]: positivo, o devido que as cauções não cobrem; negativo, o crédito que as sugestões não cobrem),
 * para o operador receber ou reembolsar pelo caminho de hoje.
 */
data class FolioDepositSettlement(
    val folioId: FolioId,
    val number: DocumentNumber,
    val balance: Money,
    val captures: List<DepositCapture>,
    val releases: List<DepositRelease>,
    val refundSuggestions: List<DepositRefundSuggestion>,
    val remaining: Money,
)

/**
 * O acerto da caução recusado (`409 DEPOSIT_SETTLEMENT_IN_PROGRESS`, M7 E27 D2): a conta tem caução, captura,
 * liberação, cobrança ou devolução ainda em andamento; os ids dos que seguram o acerto vão no problema. Espere a
 * confirmação (ou a alocação) e repita.
 */
class DepositSettlementInProgressException(
    val cardAuthorizationRequestIds: List<CardAuthorizationRequestId>,
    val receiptRequestIds: List<ReceiptRequestId>,
    val refundRequestIds: List<RefundRequestId>,
) : ConflictException(
        BillingErrorCodes.DEPOSIT_SETTLEMENT_IN_PROGRESS,
        "A conta tem caução, captura, liberação ou devolução em andamento: espere a confirmação e repita o acerto.",
    ) {
    override val problemProperties: Map<String, Any>
        get() =
            mapOf(
                "cardAuthorizationRequestIds" to cardAuthorizationRequestIds.map { it.value.toString() },
                "receiptRequestIds" to receiptRequestIds.map { it.value.toString() },
                "refundRequestIds" to refundRequestIds.map { it.value.toString() },
            )
}

/** Id de um código de lançamento. */
@JvmInline
value class TransactionCodeId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): TransactionCodeId = TransactionCodeId(UuidV7.generate())
    }
}

/** Id de uma conta (folio). */
@JvmInline
value class FolioId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): FolioId = FolioId(UuidV7.generate())
    }
}

/** Id de uma regra de roteamento (M3 E05). */
@JvmInline
value class RoutingRuleId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): RoutingRuleId = RoutingRuleId(UuidV7.generate())
    }
}

/** Id de um lançamento. */
@JvmInline
value class PostingId(
    override val value: UUID,
) : TypedId {
    override fun toString(): String = value.toString()

    companion object {
        fun new(): PostingId = PostingId(UuidV7.generate())
    }
}

/**
 * Chave estável dos códigos de lançamento pré-carregados (decisão do usuário em 2026-10-17): os outros módulos
 * acham o código por ela ([BillingApi.transactionCode]), nunca pelo código curto, que o gestor pode trocar.
 */
enum class TransactionCodeKey {
    /** Diária (código inicial `DIARIA`, grupo `ROOM`, sem taxa de serviço). */
    ROOM_CHARGE,

    /** Multa de cancelamento (código inicial `MULTA-CANC`, grupo `FEES`). */
    CANCELLATION_FEE,

    /** Multa de no-show (código inicial `MULTA-NOSHOW`, grupo `FEES`). */
    NO_SHOW_FEE,

    /** Taxa de serviço (código inicial `TX-SERVICO`, grupo `SERVICE_CHARGE`), lançada pela E06. */
    SERVICE_CHARGE,

    /** Alimentos e bebidas (código inicial `AB`, grupo `FOOD_BEVERAGE`, com taxa de serviço). */
    FOOD_BEVERAGE,

    /** Lavanderia (código inicial `LAVANDERIA`, grupo `LAUNDRY`). */
    LAUNDRY,

    /** Taxa de turismo (código inicial `TX-TURISMO`, grupo `TAXES`). */
    TOURISM_FEE,

    /** Lançamento avulso (código inicial `AVULSO`, grupo `OTHER`). */
    MISCELLANEOUS,
}

/**
 * Tipo do código de lançamento: diz a natureza e o sinal do lançamento normal. Fixo desde a criação do código.
 */
enum class TransactionCodeKind {
    /** Débito de consumo ou serviço (diária, A&B, lavanderia); o único que aceita taxa de serviço. */
    CHARGE,

    /** Multa (cancelamento, no-show), débito. */
    PENALTY,

    /** Taxa de serviço (Lei 13.419/2017), débito lançado à parte (E06). */
    SERVICE_CHARGE,

    /** Taxa ou tributo cobrado do hóspede (taxa de turismo), débito. */
    TAX,

    /** Crédito na conta (abatimento, cortesia): o lançamento normal tem valor **negativo**. */
    CREDIT,
}

/**
 * Grupo de receita do código (relatórios e a taxa de serviço como repasse). Lista fixa: um grupo novo exige
 * migração e código (decisão do usuário em 2026-10-17). Fixo desde a criação do código.
 *
 * [passThrough]: o valor lançado no grupo é **repasse**, não receita do hotel (RN-10, M3 E06): só a taxa de serviço
 * ([SERVICE_CHARGE]), repassada aos empregados (Lei 13.419/2017); o relatório de arrecadação (M6/M10) a separa da
 * receita por aqui.
 */
enum class RevenueGroup(
    val passThrough: Boolean = false,
) {
    ROOM,
    FOOD_BEVERAGE,
    SERVICE_CHARGE(passThrough = true),
    FEES,
    TAXES,
    LAUNDRY,
    OTHER,
}

/**
 * Tipo do dono de uma conta (decisão do usuário em 2026-10-17): lista fixa, um tipo novo entra por migração e
 * código. O id é opaco: o `billing` não conhece reservas, grupos nem eventos; só `COMPANY` é conferido pela
 * `GuestsApi`.
 */
enum class FolioOwnerType {
    RESERVATION,
    GROUP,
    EVENT,
    COMPANY,

    /** Conta avulsa (sem reserva); sem id informado, o dono é a própria conta. */
    WALK_IN,
}

/** O dono de uma conta: tipo e id opaco (ARCHITECTURE §3.2). */
data class FolioOwner(
    val type: FolioOwnerType,
    val id: UUID,
)

/**
 * Situação da conta. Encerrada (M3 E10): só com saldo zero e sem caução em aberto; não recebe lançamento, pagamento
 * nem caução; reaberta só por ação sensível.
 */
enum class FolioStatus {
    OPEN,
    CLOSED,
}

/** Origem de um lançamento (RF-CTA-02). Pela API HTTP, sempre `MANUAL`. */
enum class PostingSource {
    MANUAL,
    POS,
    END_OF_DAY,
    LAUNDRY,
    EVENT,
}

/** Tipo de lançamento: o normal e as correções vinculadas a um normal (RF-CTA-03). */
enum class PostingType {
    REGULAR,

    /** Estorno: o inverso de tudo o que ainda resta do original (o original menos os ajustes). Um por original. */
    REVERSAL,

    /** Ajuste parcial: sinal oposto ao do original, até o que ainda resta dele. */
    ADJUSTMENT,

    /**
     * Saída de uma transferência ou divisão (RF-CTA-05, M3 E05): na conta de origem, o inverso da parte transferida
     * do lançamento citado (`correctsId`), que continua intacto.
     */
    TRANSFER_OUT,

    /**
     * Entrada de uma transferência ou divisão: na conta de destino, a parte transferida, vinculada à saída
     * (`transferredFromId`); é estornada, ajustada e transferida como um lançamento normal. A entrada da taxa de
     * serviço de um item transferido também cita a entrada do item (`serviceChargeForId`).
     */
    TRANSFER_IN,

    /**
     * Taxa de serviço (RF-CTA-14, RN-10, M3 E06): lançada pelo `billing` junto de um item cujo código a aceita, no
     * código `TX-SERVICO` (`TransactionCodeKey.SERVICE_CHARGE`), na mesma conta do item, vinculada a ele
     * (`serviceChargeForId`) e com o percentual aplicado guardado (`serviceChargeRate`). Acompanha o item no estorno,
     * no ajuste, na transferência e na divisão; à parte, só sai pela remoção a pedido do cliente (um estorno).
     */
    SERVICE_CHARGE,
}

/** Um código de lançamento para os módulos de cima. [serviceChargeRate] nulo: cai na padrão do hotel (H4). */
data class TransactionCodeSummary(
    val id: TransactionCodeId,
    val key: TransactionCodeKey?,
    val code: String,
    val name: String,
    val kind: TransactionCodeKind,
    val revenueGroup: RevenueGroup,
    val serviceChargeApplies: Boolean,
    val serviceChargeRate: Percent?,
    val active: Boolean,
)

/**
 * Uma conta com o saldo: a soma dos lançamentos menos o recebido (pagamentos menos reembolsos, desde a E08).
 * [closedOn]: a data operacional do encerramento corrente (nula na conta aberta; M3 E10).
 */
data class FolioSummary(
    val id: FolioId,
    val number: DocumentNumber,
    val owner: FolioOwner,
    val payerCompanyId: CompanyId?,
    val creditLimit: Money?,
    val status: FolioStatus,
    val openedOn: LocalDate,
    val balance: Money,
    val closedOn: LocalDate? = null,
)

/**
 * O saldo de um dono (M3 E10, RN-06): as contas dele, da mais antiga para a mais nova, e a soma dos saldos. Sem conta,
 * o total é zero e o dono está quitado.
 */
data class OwnerBalance(
    val owner: FolioOwner,
    val folios: List<FolioSummary>,
) {
    /** A soma dos saldos das contas (informativa: a quitação é por conta, [settled]). */
    val total: Money get() = folios.fold(Money.ZERO) { sum, folio -> sum + folio.balance }

    /** Todas as contas com saldo zero (RN-06: o check-out exige saldo zero em todas as contas da reserva). */
    val settled: Boolean get() = folios.all { it.balance.isZero() }

    /** As contas ainda abertas. */
    val openFolios: List<FolioSummary> get() = folios.filter { it.status == FolioStatus.OPEN }
}

/**
 * Uma conta nova. [owner] com `WALK_IN` aceita id nulo (o dono passa a ser a própria conta); os outros tipos exigem
 * o id. [creditLimit] nulo: sem limite.
 */
data class NewFolio(
    val ownerType: FolioOwnerType,
    val ownerId: UUID?,
    val payerCompanyId: CompanyId? = null,
    val creditLimit: Money? = null,
)

/**
 * Um lançamento novo: quantidade positiva com até 3 casas (até 9999,999), valor unitário positivo (até
 * 1.000.000,00), descrição opcional (até 200; vazia, o nome do código) e a origem.
 *
 * [serviceChargeRate] (M3 E06, H4): o percentual da taxa de serviço informado pelo módulo de origem (o `pos`, no M8,
 * passa o do ponto de venda), de 0 a 100 (fora, `400 POSTING_INVALID`, campo `serviceChargeRate`). Só vale num código
 * que aceita a taxa (`serviceChargeApplies`); nulo, vale o do código, senão o padrão do hotel. Num código sem a taxa,
 * é ignorado.
 *
 * [sourceReference] (M5 E04, H14): a chave do fato de origem, estável entre repetições (ids, datas e o tipo da
 * cobrança, nunca dado pessoal; letras, dígitos e `. _ : -`, até 200; fora, `400 POSTING_INVALID`, campo
 * `sourceReference`). Com a chave, [BillingApi.post] lança uma vez só: se a chave já foi lançada (em qualquer conta,
 * aberta ou encerrada), devolve o lançamento existente sem gravar nem auditar nada. Sem a chave, nunca deduplica.
 */
data class NewPosting(
    val transactionCodeId: TransactionCodeId,
    val unitPrice: Money,
    val quantity: BigDecimal = BigDecimal.ONE,
    val description: String? = null,
    val source: PostingSource,
    val serviceChargeRate: Percent? = null,
    val sourceReference: String? = null,
)

/**
 * Um lançamento gravado. Roteado (M3 E05): [folioId] é a conta de destino, [routedFromFolioId] a conta em que foi
 * pedido e [routingRuleId] a regra dela que o desviou. A entrada de uma transferência cita a saída em
 * [transferredFromId]. Taxa de serviço (M3 E06): [serviceChargeForId] é o item, [serviceChargeRate] o percentual
 * aplicado; no item devolvido por [BillingApi.post], [serviceCharge] é a taxa lançada junto (nula sem taxa).
 */
data class PostingSummary(
    val id: PostingId,
    val folioId: FolioId,
    val transactionCodeId: TransactionCodeId,
    val type: PostingType,
    val quantity: BigDecimal,
    val unitPrice: Money,
    val amount: Money,
    val source: PostingSource,
    val businessDate: LocalDate,
    val postedAt: Instant,
    val postedBy: UserId?,
    val correctsId: PostingId?,
    val routedFromFolioId: FolioId? = null,
    val routingRuleId: RoutingRuleId? = null,
    val transferredFromId: PostingId? = null,
    val serviceChargeForId: PostingId? = null,
    val serviceChargeRate: Percent? = null,
    val serviceCharge: PostingSummary? = null,
    val sourceReference: String? = null,
)
