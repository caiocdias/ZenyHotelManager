package com.zeny.hotel.billing.web

import com.zeny.hotel.billing.PaymentMethod
import com.zeny.hotel.billing.ReceiptChargeSending
import com.zeny.hotel.billing.ReceiptChargeStatus
import com.zeny.hotel.billing.ReceiptRequestStatus
import com.zeny.hotel.billing.application.ReceiptRequestPix
import com.zeny.hotel.billing.application.ReceiptRequestView
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.Money
import io.swagger.v3.oas.annotations.media.Schema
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

private const val MAX_EXPIRES_IN_MINUTES = 10080L

@Schema(
    description =
        "O pedido de recebimento Pix na conta (E15 do M7). Entrada estrita: campo desconhecido, texto onde se espera " +
            "número ou booleano, e número onde se espera texto são `400 VALIDATION_FAILED` com o campo.",
)
@JsonDeserialize(using = StrictReceiptRequestBody::class)
data class RequestReceiptRequest(
    @field:Schema(
        description =
            "A forma do recebimento. Só `PIX` tem cobrança integrada: outra forma é 422 " +
                "`RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`.",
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
        description = "Validade da cobrança em minutos, inteiro de 1 a 10080 (padrão 30).",
        minimum = "1",
        maximum = "10080",
        example = "30",
    )
    @field:Min(1)
    @field:Max(MAX_EXPIRES_IN_MINUTES)
    val expiresInMinutes: Int? = null,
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
                "conciliação): não mostre o QR.",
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
            )
    }
}

/**
 * Lê o corpo do pedido sem a leniência do Jackson do projeto (que ignora campo desconhecido e coage número, texto e
 * booleano entre si): campo desconhecido, `amount` que não é texto decimal de [Money], `method` fora das formas,
 * `deposit` que não é `true` ou `false` e `expiresInMinutes` que não é um inteiro do JSON são erro de formato **do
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
        val FIELDS = setOf("method", "amount", "deposit", "expiresInMinutes")
    }
}
