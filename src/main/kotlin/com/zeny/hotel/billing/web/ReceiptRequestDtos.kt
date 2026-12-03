package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.CardReportOutcome
import com.zeny.hotel.billing.CardVerification
import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.application.CardInfo
import com.zeny.hotel.billing.application.ReceiptRequestPix
import com.zeny.hotel.billing.application.ReceiptRequestView
import com.zeny.hotel.payments.CardReport
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.NoCardNumber
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.MismatchedInputException
import java.time.Instant
import java.util.UUID

private const val MAX_EXPIRES_IN_MINUTES = 10080L

@Schema(
    description =
        "O pedido de recebimento Pix ou por cartão na conta (E15, E03 e E22 do M7). Entrada estrita: campo " +
            "desconhecido, texto onde se espera número ou booleano, e número onde se espera texto são " +
            "`400 VALIDATION_FAILED` com o campo.",
)
@JsonDeserialize(using = StrictReceiptRequestBody::class)
data class RequestReceiptRequest(
    @field:Schema(
        description =
            "A forma do recebimento: `PIX` (sem `card`) ou `CREDIT_CARD`/`DEBIT_CARD` (com `card`, no terminal TEF " +
                "ou num terminal Smart POS). " +
                "Outra forma, ou a combinação errada com `card`, é 422 `RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`.",
    )
    @field:NotNull
    val method: PaymentMethodRequest?,
    @field:Schema(
        description = "Valor a receber (0,01 a 1.000.000,00), como texto decimal com até 2 casas.",
        example = "150.00",
    )
    @field:NotNull
    val amount: Money?,
    @field:Schema(description = "Marca o recebimento como depósito (sinal antes da chegada, RF-CTA-07).")
    val deposit: Boolean = false,
    @field:Schema(
        description =
            "Validade da cobrança em minutos, inteiro de 1 a 10080 (padrão 30). No cartão, de 1 a 60 (padrão a do " +
                "modo, TEF ou Smart POS); fora disso, 400 `PAYMENT_INTENT_INVALID`.",
        minimum = "1",
        maximum = "10080",
        example = "30",
    )
    @field:Min(1)
    @field:Max(MAX_EXPIRES_IN_MINUTES)
    val expiresInMinutes: Int? = null,
    @field:Schema(
        description =
            "Só no cartão (`CREDIT_CARD`/`DEBIT_CARD`, obrigatório nele): como o cartão é passado, `TEF` ou " +
                "`SMART_POS` (com o `terminal`).",
        nullable = true,
    )
    @field:Valid
    val card: CardRequest? = null,
)

@Schema(description = "Como o cartão de um pedido de recebimento é passado.")
data class CardRequest(
    @field:Schema(
        description =
            "O modo: `TEF` (o terminal do hotel; o cliente reporta a venda em `card-result`) ou `SMART_POS` (um " +
                "terminal do adquirente, que recebe a order pelo provedor; a venda é confirmada pela consulta ao " +
                "provedor).",
    )
    @field:NotNull
    val mode: CardMode?,
    @field:Schema(
        description =
            "Só no `SMART_POS`, e obrigatório nele (no `TEF`, ou ausente no `SMART_POS`: 400 `VALIDATION_FAILED` " +
                "no campo): o apelido do terminal, um dos de `GET /card-terminals` (`[A-Z0-9_-]`, até 32). Apelido " +
                "que não está configurado: 400 `CARD_TERMINAL_UNKNOWN` no campo. **Nunca** o número do cartão.",
        nullable = true,
        pattern = TERMINAL_PATTERN,
        maxLength = TERMINAL_MAX_LENGTH,
        example = "POS-1",
    )
    @field:Pattern(regexp = TERMINAL_PATTERN)
    @field:NoCardNumber
    val terminal: String? = null,
)

private const val TERMINAL_PATTERN = "^[A-Z0-9_-]{1,32}$"
private const val TERMINAL_MAX_LENGTH = 32

@Schema(description = "O cartão de um pedido de recebimento ou de um pagamento (sem NSU, autorização nem número).")
data class CardResponse(
    @field:Schema(
        description =
            "Como o cartão foi passado: `TEF` ou `SMART_POS`. A lista pode crescer (`x-extensible-enum`): trate um " +
                "valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val mode: CardMode,
    @field:Schema(
        description =
            "O terminal da venda. No TEF, o que reportou a venda (nulo antes de haver venda gravada); no Smart POS, " +
                "o apelido do terminal, já antes da venda.",
        nullable = true,
    )
    val terminalId: String?,
    @field:Schema(
        description =
            "O adquirente: no TEF, o informado pelo terminal, se houve; no Smart POS, o código do provedor, depois " +
                "da venda.",
        nullable = true,
    )
    val acquirer: String?,
    @field:Schema(
        description =
            "`UNVERIFIED`: a venda foi reportada pelo cliente (TEF) e ainda não foi conciliada com a fonte do " +
                "adquirente. `PROVIDER_CONFIRMED`: a venda do Smart POS foi confirmada pela consulta ao provedor do " +
                "adquirente. `RECONCILED`: a venda do TEF foi casada com a transação do extrato do adquirente pela " +
                "conciliação. Nulo antes de haver venda gravada. A lista pode crescer (`x-extensible-enum`): trate " +
                "um valor desconhecido sem falhar.",
        nullable = true,
    )
    @field:ExtensibleEnum
    val verification: CardVerification?,
    @field:Schema(
        description =
            "A situação da cobrança no `payments`: `PENDING`, `SUCCEEDED`, `FAILED` (recusada ou cancelada no " +
                "terminal) ou `EXPIRED`. A recusa e o vencimento não mudam o pedido (`AWAITING_PAYMENT`): lê-se " +
                "aqui, para esperar ou abrir outro pedido. No Smart POS, `EXPIRED` sem `held` quer dizer que a " +
                "intenção venceu: se a order chegou ao terminal, o servidor pediu o cancelamento dela, e uma " +
                "aprovação que ainda aconteça vira divergência e vai à conciliação (E05); confira no terminal " +
                "antes de cobrar de novo. Num pagamento registrado, `chargeStatus` é a situação da cobrança e " +
                "fica `SUCCEEDED` mesmo depois de um estorno (o estorno é o pedido de reembolso e a linha de " +
                "reembolso). A lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem " +
                "falhar.",
    )
    @field:ExtensibleEnum
    val chargeStatus: ReceiptChargeStatus,
    @field:Schema(
        description =
            "Só no Smart POS e só na leitura do pedido de recebimento (nulo no TEF e no pagamento): a situação do " +
                "envio da order ao terminal, `PENDING` (o job repete o envio), `SENT`, `FAILED` ou `DISMISSED`. A " +
                "lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar.",
        nullable = true,
    )
    @field:ExtensibleEnum
    val requestStatus: ReceiptChargeSending?,
    @field:Schema(
        description =
            "Só no Smart POS e só na leitura do pedido de recebimento (nulo no TEF e no pagamento): a intenção está " +
                "segura à espera da conciliação (a order ficou divergente ou desconhecida). Com `chargeStatus`: " +
                "`PENDING` e `held`, não cobre de novo, espere a conciliação; `EXPIRED` ou `FAILED` e `held`, o " +
                "dinheiro pode ter saído: um novo pedido só depois de conferir; `SUCCEEDED` e `held`, o pagamento " +
                "vale, e a conciliação confere o que o adquirente mostrou depois. `EXPIRED` sem `held`: se a order " +
                "chegou ao terminal, o servidor pediu o cancelamento dela; uma aprovação que ainda aconteça vira " +
                "divergência e vai à conciliação (E05), então confira no terminal antes de cobrar de novo.",
        nullable = true,
    )
    val held: Boolean?,
) {
    companion object {
        fun of(card: CardInfo) =
            CardResponse(
                card.mode,
                card.terminalId,
                card.acquirer,
                card.verification,
                card.chargeStatus,
                card.requestStatus,
                card.held,
            )
    }
}

@Schema(description = "Um terminal Smart POS que o cliente pode escolher no pedido de recebimento.")
data class CardTerminalResponse(
    @field:Schema(description = "O apelido do terminal (nunca o id dele no adquirente).", example = "POS-1")
    val terminal: String,
)

@JsonDeserialize(using = StrictCardResultBody::class)
@Schema(
    description =
        "O resultado de uma operação de cartão no terminal TEF (a venda de um pedido de recebimento ou o estorno " +
            "de um " +
            "pedido de reembolso). Entrada estrita: campo desconhecido, número onde se " +
            "espera texto e texto ou número onde se espera booleano são `400 VALIDATION_FAILED` com o campo. " +
            "**Nunca** envie o número do cartão nem o CVV (PCI-DSS, " +
            "RNF-10): só os dados da transação.",
)
data class CardResultRequest(
    @field:Schema(description = "O terminal que passou a operação (`[A-Za-z0-9_-]`, até 32; guardado em maiúsculas).")
    @field:NotNull
    @field:NoCardNumber
    val terminalId: String?,
    @field:Schema(description = "O adquirente (`[A-Za-z0-9_]`, até 30), se o terminal informa.", nullable = true)
    @field:NoCardNumber
    val acquirer: String? = null,
    @field:Schema(
        description =
            "NSU da operação (no estorno, o NSU do estorno, não o da venda): até 20 letras e dígitos, com no " +
                "máximo 12 " +
                "dígitos. Obrigatório na operação aprovada.",
        nullable = true,
    )
    @field:NoCardNumber
    val nsu: String? = null,
    @field:Schema(
        description = "Código de autorização (até 20 letras e dígitos, no máximo 12 dígitos).",
        nullable = true,
    )
    @field:NoCardNumber
    val authorizationCode: String? = null,
    @field:Schema(description = "A bandeira (só letras e espaços, até 20).", nullable = true)
    @field:NoCardNumber
    val brand: String? = null,
    @field:Schema(description = "Exatamente os 4 últimos dígitos (nunca o número completo).", nullable = true)
    @field:NoCardNumber
    val last4: String? = null,
    @field:Schema(description = "O valor da operação: tem de ser o do pedido.", example = "150.00")
    @field:NotNull
    val amount: Money?,
    @field:Schema(description = "Se o terminal aprovou a operação.")
    @field:NotNull
    val approved: Boolean?,
    @field:Schema(
        description = "O código de recusa do terminal (até 6 letras e dígitos), só na recusa.",
        nullable = true,
    )
    @field:NoCardNumber
    val declineCode: String? = null,
) {
    /** O reporte conferido e normalizado (a defesa no domínio do número de cartão e dos formatos). */
    fun toReport(): CardReport =
        CardReport(
            checkNotNull(terminalId),
            acquirer,
            nsu,
            authorizationCode,
            brand,
            last4,
            checkNotNull(amount),
            checkNotNull(approved),
            declineCode,
        )
}

@Schema(description = "O que o reporte do terminal fez com a operação (a venda ou o estorno).")
data class CardResultResponse(
    @field:Schema(
        description =
            "`RECORDED`: a operação (a venda ou o estorno) foi gravada e será registrada na conta: o cliente pode " +
                "confirmá-la no terminal. `DISCREPANCY`: aprovada depois de a cobrança ou o estorno já estar final: " +
                "gravada para a conciliação, sem registro na conta: desfaça a operação no terminal se ainda puder. " +
                "`DECLINED`: recusa, nada a confirmar. A lista pode crescer (`x-extensible-enum`): trate um valor " +
                "desconhecido como não confirmar.",
    )
    @field:ExtensibleEnum
    val outcome: CardReportOutcome,
)

@Schema(description = "O Pix de um pedido de recebimento (só quando a forma é `PIX`).")
data class ReceiptRequestPixResponse(
    @field:Schema(description = "O identificador da cobrança no provedor (`txid`).")
    val txid: String,
    @field:Schema(
        description =
            "O Pix copia e cola (o conteúdo do QR), da chave do recebedor. Só vem com a cobrança `PENDING` e não " +
                "segurada por divergência (`held`) e depois de o provedor criá-la; paga, vencida, recusada ou " +
                "segurada, nunca. Nunca vai à trilha nem ao log.",
        nullable = true,
    )
    val copyAndPaste: String?,
    @field:Schema(description = "Até quando a cobrança pode ser paga.")
    val expiresAt: Instant,
    @field:Schema(
        description =
            "A situação da cobrança no `payments`: `PENDING`, `SUCCEEDED`, `FAILED` ou `EXPIRED`. A lista pode " +
                "crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar. O vencimento não muda o " +
                "pedido: lê-se aqui.",
    )
    @field:ExtensibleEnum
    val chargeStatus: ReceiptChargeStatus,
    @field:Schema(
        description =
            "A situação do envio ao provedor: `PENDING` (o job repete o envio), `SENT`, `FAILED` ou `DISMISSED`. A " +
                "lista pode crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val requestStatus: ReceiptChargeSending,
    @field:Schema(
        description =
            "A cobrança pendente está segurada por uma divergência de confirmação (o dinheiro já chegou, à espera da " +
                "conciliação): não mostre o QR. Com a cobrança `FAILED`, `held` verdadeiro diz que ela teve uma " +
                "divergência que segura (o dinheiro pode ter chegado) e não foi resolvida, ou que foi encerrada pela " +
                "resolução com uma transação do provedor de outro valor ainda na conciliação: o dinheiro pode ter " +
                "saído, um novo pedido só depois de conferir.",
    )
    val held: Boolean,
) {
    companion object {
        fun of(charge: ReceiptRequestPix) =
            ReceiptRequestPixResponse(
                charge.txid,
                charge.copyAndPaste,
                charge.expiresAt,
                charge.chargeStatus,
                charge.sending,
                charge.held,
            )
    }

    override fun toString(): String = "ReceiptRequestPixResponse(chargeStatus=$chargeStatus, held=$held)"
}

@Schema(description = "Um pedido de recebimento na conta, neutro quanto à forma.")
data class ReceiptRequestResponse(
    val id: UUID,
    val folioId: UUID,
    @field:Schema(description = "A forma do recebimento (trate um valor desconhecido sem falhar).")
    @field:ExtensibleEnum
    val method: PaymentMethod,
    val amount: Money,
    val deposit: Boolean,
    @field:Schema(
        description =
            "`AWAITING_PAYMENT` (a cobrança foi pedida), `UNALLOCATED` (o pagamento chegou e espera a alocação) ou " +
                "`RECORDED` (virou o pagamento da conta). A lista pode crescer (`x-extensible-enum`): trate um " +
                "valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val status: ReceiptRequestStatus,
    @field:Schema(description = "Quem pediu (o turno de caixa dele recebe o pagamento).")
    val requestedBy: UUID,
    val requestedAt: Instant,
    @field:Schema(
        description = "Quando o pagamento foi confirmado (nulo enquanto `AWAITING_PAYMENT`).",
        nullable = true,
    )
    val confirmedAt: Instant?,
    @field:Schema(description = "O pagamento registrado na conta (só em `RECORDED`).", nullable = true)
    val paymentId: UUID?,
    @field:Schema(description = "O Pix do pedido (nulo se a forma não é Pix).", nullable = true)
    val pix: ReceiptRequestPixResponse?,
    @field:Schema(description = "O cartão do pedido (nulo se a forma não é cartão).", nullable = true)
    val card: CardResponse?,
) {
    companion object {
        fun of(view: ReceiptRequestView) =
            ReceiptRequestResponse(
                view.id.value,
                view.folioId.value,
                view.method,
                view.amount,
                view.deposit,
                view.status,
                view.requestedBy.value,
                view.requestedAt,
                view.confirmedAt,
                view.paymentId?.value,
                view.pix?.let(ReceiptRequestPixResponse::of),
                view.card?.let(CardResponse::of),
            )
    }
}

/**
 * Lê o corpo do pedido sem a leniência do Jackson do projeto (que ignora campo desconhecido e coage número, texto e
 * booleano entre si): campo desconhecido (também no `card`), `amount` que não é texto decimal de [Money], `method` fora
 * das formas, `deposit` que não é `true` ou `false`, `expiresInMinutes` que não é um inteiro do JSON e
 * `card.terminal` que não é texto são erro de formato **do
 * campo** (`400 VALIDATION_FAILED`, sem repetir o valor). Campo ausente ou `null` fica sem valor (`method` e `amount`
 * são exigidos depois, pela validação).
 */
internal class StrictReceiptRequestBody : ValueDeserializer<RequestReceiptRequest>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): RequestReceiptRequest {
        val body = context.readTree(parser)
        if (!body.isObject) {
            return context.handleUnexpectedToken(
                RequestReceiptRequest::class.java,
                parser,
            ) as RequestReceiptRequest
        }
        body.propertyNames().forEach { name ->
            if (name !in FIELDS) throw invalid(parser, name, "campo desconhecido")
        }
        return RequestReceiptRequest(
            body.field("method") { enum(parser, it) },
            body.field("amount") { money(parser, it) },
            body.field("deposit") { flag(parser, it) } ?: false,
            body.field("expiresInMinutes") { integer(parser, it) },
            body.field("card") { card(parser, it) },
        )
    }

    private fun <T> JsonNode.field(
        name: String,
        read: (Pair<String, JsonNode>) -> T,
    ): T? = get(name)?.takeUnless { it.isNull }?.let { read(name to it) }

    private fun enum(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): PaymentMethodRequest =
        PaymentMethodRequest.entries.singleOrNull { field.second.isString && it.name == field.second.asString() }
            ?: throw invalid(parser, field.first, "forma desconhecida")

    private fun money(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Money =
        try {
            if (field.second.isString) Money.of(field.second.asString()) else null
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw invalid(parser, field.first, "valor monetário inválido")

    private fun flag(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Boolean =
        if (field.second.isBoolean) field.second.asBoolean() else throw invalid(parser, field.first, "booleano")

    private fun integer(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Int =
        if (field.second.isIntegralNumber && field.second.canConvertToInt()) {
            field.second.asInt()
        } else {
            throw invalid(parser, field.first, "inteiro")
        }

    @Suppress("ThrowsCount") // um erro de formato por campo do subobjeto
    private fun card(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): CardRequest {
        val node = field.second
        if (!node.isObject) throw invalid(parser, field.first, "objeto")
        node.propertyNames().forEach { name ->
            if (name !in CARD_FIELDS) throw invalid(parser, "${field.first}.$name", "campo desconhecido")
        }
        val mode =
            node.get("mode")?.takeUnless { it.isNull }?.let { value ->
                CardMode.entries.singleOrNull { value.isString && it.name == value.asString() }
                    ?: throw invalid(parser, "${field.first}.mode", "modo desconhecido")
            }
        val terminal =
            node.get("terminal")?.takeUnless { it.isNull }?.let { value ->
                if (value.isString) value.asString() else throw invalid(parser, "${field.first}.terminal", "texto")
            }
        return CardRequest(mode, terminal)
    }

    /** Erro de formato do campo [field]: o caminho dele vai no problema; a mensagem não leva o valor. */
    private fun invalid(
        parser: JsonParser,
        field: String,
        reason: String,
    ): MismatchedInputException =
        MismatchedInputException
            .from(parser, RequestReceiptRequest::class.java, "Campo inválido ($reason)")
            .also { it.prependPath(RequestReceiptRequest::class.java, field) }

    private companion object {
        val FIELDS = setOf("method", "amount", "deposit", "expiresInMinutes", "card")
        val CARD_FIELDS = setOf("mode", "terminal")
    }
}

/**
 * Lê o corpo do `card-result` sem a leniência do Jackson do projeto, no molde de [StrictReceiptRequestBody]: campo
 * desconhecido, texto que não é texto JSON, `amount` que não é texto decimal de [Money] e `approved` que não é
 * `true` ou `false` (sem coerção de 0/1 nem de texto) são erro de formato **do campo** (`400 VALIDATION_FAILED`, sem
 * repetir o valor). Campo ausente ou `null` fica sem valor (a validação exige `terminalId`, `amount` e `approved`).
 */
internal class StrictCardResultBody : ValueDeserializer<CardResultRequest>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): CardResultRequest {
        val body = context.readTree(parser)
        if (!body.isObject) {
            return context.handleUnexpectedToken(CardResultRequest::class.java, parser) as CardResultRequest
        }
        body.propertyNames().forEach { name ->
            if (name !in FIELDS) throw invalid(parser, name, "campo desconhecido")
        }
        return CardResultRequest(
            terminalId = body.field("terminalId") { text(parser, it) },
            acquirer = body.field("acquirer") { text(parser, it) },
            nsu = body.field("nsu") { text(parser, it) },
            authorizationCode = body.field("authorizationCode") { text(parser, it) },
            brand = body.field("brand") { text(parser, it) },
            last4 = body.field("last4") { text(parser, it) },
            amount = body.field("amount") { money(parser, it) },
            approved = body.field("approved") { flag(parser, it) },
            declineCode = body.field("declineCode") { text(parser, it) },
        )
    }

    private fun <T> JsonNode.field(
        name: String,
        read: (Pair<String, JsonNode>) -> T,
    ): T? = get(name)?.takeUnless { it.isNull }?.let { read(name to it) }

    private fun text(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): String = if (field.second.isString) field.second.asString() else throw invalid(parser, field.first, "texto")

    private fun money(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Money =
        try {
            if (field.second.isString) Money.of(field.second.asString()) else null
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw invalid(parser, field.first, "valor monetário inválido")

    private fun flag(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Boolean =
        if (field.second.isBoolean) field.second.asBoolean() else throw invalid(parser, field.first, "booleano")

    /** Erro de formato do campo [field]: o caminho dele vai no problema; a mensagem não leva o valor. */
    private fun invalid(
        parser: JsonParser,
        field: String,
        reason: String,
    ): MismatchedInputException =
        MismatchedInputException
            .from(parser, CardResultRequest::class.java, "Campo inválido ($reason)")
            .also { it.prependPath(CardResultRequest::class.java, field) }

    private companion object {
        val FIELDS =
            setOf(
                "terminalId",
                "acquirer",
                "nsu",
                "authorizationCode",
                "brand",
                "last4",
                "amount",
                "approved",
                "declineCode",
            )
    }
}
