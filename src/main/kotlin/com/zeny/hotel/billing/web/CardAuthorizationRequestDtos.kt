package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.CardAuthorizationRequestStatus
import com.zeny.hotel.billing.CardMode
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.application.CardAuthorizationRequestView
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.MismatchedInputException
import java.time.Instant
import java.util.UUID

private const val MAX_WINDOW_MINUTES = 60L

@Schema(
    description =
        "O pedido de caução por cartão integrada na conta (E04 do M7). Entrada estrita: campo desconhecido, texto " +
            "onde se espera número e número onde se espera texto são `400 VALIDATION_FAILED` com o campo.",
)
@JsonDeserialize(using = StrictCardAuthorizationRequestBody::class)
data class RequestCardAuthorizationRequest(
    @field:Schema(
        description = "Valor a reter no cartão (0,01 a 1.000.000,00), como texto decimal com até 2 casas.",
        example = "500.00",
    )
    @field:NotNull
    val amount: Money?,
    @field:Schema(description = "Como o cartão é passado: `TEF` (o cliente reporta) ou `SMART_POS` (com o `terminal`).")
    @field:NotNull
    @field:Valid
    val card: CardRequest?,
    @field:Schema(
        description =
            "A janela, em minutos, para o terminal reportar ou a order ser verificada: inteiro de 1 a 60 (padrão a " +
                "do modo, TEF ou Smart POS).",
        minimum = "1",
        maximum = "60",
        nullable = true,
    )
    @field:Min(1)
    @field:Max(MAX_WINDOW_MINUTES)
    val expiresInMinutes: Int? = null,
)

@Schema(
    description =
        "A captura, total ou parcial, de uma caução por cartão integrada (E04 do M7). Entrada estrita: campo " +
            "desconhecido e `amount` que não é texto decimal são `400 VALIDATION_FAILED` com o campo.",
)
@JsonDeserialize(using = StrictCaptureCardAuthorizationBody::class)
data class CaptureCardAuthorizationRequest(
    @field:Schema(
        description = "Valor a capturar (0,01 até o pré-autorizado), como texto decimal com até 2 casas.",
        example = "300.00",
    )
    @field:NotNull
    val amount: Money?,
)

@Schema(description = "Um pedido de caução por cartão integrada na conta, com a situação lida do `payments`.")
@Suppress("LongParameterList") // as colunas da resposta
data class CardAuthorizationRequestResponse(
    val id: UUID,
    val folioId: UUID,
    @field:Schema(description = "O valor pedido (retido no cartão quando `AUTHORIZED`).", example = "500.00")
    val amount: Money,
    @field:Schema(
        description =
            "`PENDING` (aguarda o terminal ou a verificação), `AUTHORIZED` (valor retido), `DECLINED`, `EXPIRED`, " +
                "`CAPTURED` (capturada por inteiro ou parcial, com a sobra liberada) ou `RELEASED`. A lista pode " +
                "crescer (`x-extensible-enum`): trate um valor desconhecido sem falhar.",
    )
    @field:ExtensibleEnum
    val status: CardAuthorizationRequestStatus,
    @field:Schema(description = "O modo: `TEF` ou `SMART_POS` (`x-extensible-enum`).")
    @field:ExtensibleEnum
    val mode: CardMode,
    @field:Schema(
        description =
            "O terminal: no TEF, o que reportou a pré-autorização (nulo antes do reporte); no Smart POS, o apelido, " +
                "já antes da aprovação.",
        nullable = true,
    )
    val terminal: String?,
    @field:Schema(description = "Até quando o terminal pode reportar (TEF) ou a verificação pode aprovar (Smart POS).")
    val reportExpiresAt: Instant,
    @field:Schema(description = "Até quando a caução pode ser capturada (só `AUTHORIZED` em diante).", nullable = true)
    val validUntil: Instant?,
    @field:Schema(description = "O valor já capturado.", example = "0.00")
    val capturedAmount: Money,
    @field:Schema(description = "O valor já liberado do cartão.", example = "0.00")
    val releasedAmount: Money,
    @field:Schema(description = "O pedido de recebimento da captura mais recente (nulo sem captura).", nullable = true)
    val captureReceiptRequestId: UUID?,
    @field:Schema(description = "O adquirente, se informado.", nullable = true)
    val acquirer: String?,
    @field:Schema(
        description = "O NSU da pré-autorização aprovada (o terminal precisa dele para capturar).",
        nullable = true,
    )
    val nsu: String?,
    @field:Schema(description = "O código de autorização da pré-autorização aprovada.", nullable = true)
    val authorizationCode: String?,
    @field:Schema(description = "A bandeira do cartão, se informada.", nullable = true)
    val brand: String?,
    @field:Schema(description = "Os 4 últimos dígitos do cartão, se informados (nunca o número).", nullable = true)
    val last4: String?,
    @field:Schema(
        description =
            "Só no Smart POS: a situação do envio da order ao terminal (`PENDING`, o job repete o envio; `SENT`, " +
                "`FAILED` ou `DISMISSED`). `x-extensible-enum`.",
        nullable = true,
    )
    @field:ExtensibleEnum
    val requestStatus: ReceiptChargeSending?,
    @field:Schema(
        description = "Só no Smart POS: a pré-autorização está segura à espera da conciliação (order divergente).",
        nullable = true,
    )
    val held: Boolean?,
    @field:Schema(
        description = "Só no Smart POS: o envio do cancelamento da order da liberação, se pedida.",
        nullable = true,
    )
    @field:ExtensibleEnum
    val releaseStatus: ReceiptChargeSending?,
    @field:Schema(description = "Quem pediu.")
    val requestedBy: UUID,
    val requestedAt: Instant,
) {
    companion object {
        fun of(view: CardAuthorizationRequestView) =
            CardAuthorizationRequestResponse(
                view.id.value,
                view.folioId.value,
                view.amount,
                view.status,
                view.mode,
                view.terminal,
                view.reportExpiresAt,
                view.validUntil,
                view.capturedAmount,
                view.releasedAmount,
                view.captureReceiptRequestId?.value,
                view.acquirer,
                view.nsu,
                view.authorizationCode,
                view.brand,
                view.last4,
                view.requestStatus,
                view.held,
                view.releaseStatus,
                view.requestedBy.value,
                view.requestedAt,
            )
    }

    override fun toString(): String = "CardAuthorizationRequestResponse(id=$id, status=$status)"
}

/**
 * Lê o corpo do pedido sem a leniência do Jackson do projeto, no molde de [StrictReceiptRequestBody]: campo
 * desconhecido (também no `card`), `amount` que não é texto decimal de [Money], `expiresInMinutes` que não é um inteiro
 * do JSON e `card.mode` ou `card.terminal` fora do tipo são erro de formato **do campo** (`400 VALIDATION_FAILED`, sem
 * repetir o valor). Campo ausente ou `null` fica sem valor (`amount` e `card` são exigidos depois, pela validação).
 */
internal class StrictCardAuthorizationRequestBody : ValueDeserializer<RequestCardAuthorizationRequest>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): RequestCardAuthorizationRequest {
        val body = context.readTree(parser)
        if (!body.isObject) {
            return context.handleUnexpectedToken(
                RequestCardAuthorizationRequest::class.java,
                parser,
            ) as RequestCardAuthorizationRequest
        }
        body.propertyNames().forEach { name ->
            if (name !in FIELDS) throw invalid(parser, name, "campo desconhecido")
        }
        return RequestCardAuthorizationRequest(
            body.field("amount") { money(parser, it) },
            body.field("card") { card(parser, it) },
            body.field("expiresInMinutes") { integer(parser, it) },
        )
    }

    private fun <T> JsonNode.field(
        name: String,
        read: (Pair<String, JsonNode>) -> T,
    ): T? = get(name)?.takeUnless { it.isNull }?.let { read(name to it) }

    private fun money(
        parser: JsonParser,
        field: Pair<String, JsonNode>,
    ): Money =
        try {
            if (field.second.isString) Money.of(field.second.asString()) else null
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw invalid(parser, field.first, "valor monetário inválido")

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
            .from(parser, RequestCardAuthorizationRequest::class.java, "Campo inválido ($reason)")
            .also { it.prependPath(RequestCardAuthorizationRequest::class.java, field) }

    private companion object {
        val FIELDS = setOf("amount", "card", "expiresInMinutes")
        val CARD_FIELDS = setOf("mode", "terminal")
    }
}

/** Lê o corpo da captura sem a leniência do Jackson do projeto, como [StrictCardAuthorizationRequestBody]. */
internal class StrictCaptureCardAuthorizationBody : ValueDeserializer<CaptureCardAuthorizationRequest>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): CaptureCardAuthorizationRequest {
        val body = context.readTree(parser)
        if (!body.isObject) {
            return context.handleUnexpectedToken(
                CaptureCardAuthorizationRequest::class.java,
                parser,
            ) as CaptureCardAuthorizationRequest
        }
        body.propertyNames().forEach { name ->
            if (name != "amount") throw invalid(parser, name, "campo desconhecido")
        }
        val amount =
            body.get("amount")?.takeUnless { it.isNull }?.let { node ->
                try {
                    if (node.isString) Money.of(node.asString()) else null
                } catch (_: IllegalArgumentException) {
                    null
                } ?: throw invalid(parser, "amount", "valor monetário inválido")
            }
        return CaptureCardAuthorizationRequest(amount)
    }

    private fun invalid(
        parser: JsonParser,
        field: String,
        reason: String,
    ): MismatchedInputException =
        MismatchedInputException
            .from(parser, CaptureCardAuthorizationRequest::class.java, "Campo inválido ($reason)")
            .also { it.prependPath(CaptureCardAuthorizationRequest::class.java, field) }
}
