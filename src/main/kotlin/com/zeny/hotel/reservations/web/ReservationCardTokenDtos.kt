package com.zeny.hotel.reservations.web

import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.reservations.application.CardTokenCommand
import com.zeny.hotel.shared.ExtensibleEnum
import com.zeny.hotel.shared.NoCardNumber
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.MismatchedInputException
import java.time.Instant
import java.util.UUID

@JsonDeserialize(using = StrictCardTokenBody::class)
@Schema(
    description =
        "O token de cartão para garantia, gerado pelo componente do provedor. Entrada estrita: campo desconhecido, " +
            "número onde se espera texto e texto onde se espera número são `400 VALIDATION_FAILED` com o campo. " +
            "**Nunca** envie o número do cartão nem o CVV (PCI-DSS, RNF-10): o que parecer número de cartão em " +
            "qualquer campo de texto é `400 CARD_NUMBER_NOT_ACCEPTED`, sem eco do valor.",
)
data class CardTokenRequest(
    @field:Schema(description = "O token do provedor (`A-Z a-z 0-9 _ . : -`, de 8 a 255).")
    @field:NotNull
    @field:NoCardNumber
    val token: String?,
    @field:Schema(description = "A bandeira (só letras e espaços, até 20; guardada em maiúsculas).", example = "VISA")
    @field:NotNull
    @field:NoCardNumber
    val brand: String?,
    @field:Schema(description = "Exatamente os 4 últimos dígitos do cartão.", example = "4242")
    @field:NotNull
    @field:NoCardNumber
    val last4: String?,
    @field:Schema(description = "O titular (de 1 a 100 letras, espaços e `.'-`; sem dígitos).")
    @field:NotNull
    @field:NoCardNumber
    val holderName: String?,
    @field:Schema(description = "O mês da validade, de 1 a 12.", example = "12")
    @field:NotNull
    val expiryMonth: Int?,
    @field:Schema(description = "O ano da validade, de 2000 a 2099. O cartão vale até o fim do mês.", example = "2030")
    @field:NotNull
    val expiryYear: Int?,
) {
    /** O comando para o caso de uso (a conferência de formato e de número de cartão é do domínio do `payments`). */
    fun toCommand() =
        CardTokenCommand(
            checkNotNull(token),
            checkNotNull(brand),
            checkNotNull(last4),
            checkNotNull(holderName),
            checkNotNull(expiryMonth),
            checkNotNull(expiryYear),
        )

    /** Sem o token nem o titular. */
    override fun toString(): String = "CardTokenRequest(brand=$brand, last4=$last4)"
}

@Schema(
    description =
        "Um token de cartão guardado, como as escritas o devolvem: **nunca** o token do provedor nem o titular " +
            "(a resposta fica guardada pela `Idempotency-Key`).",
)
data class CardTokenResponse(
    val id: UUID,
    @field:Schema(description = "A bandeira, em maiúsculas.", example = "VISA")
    val brand: String,
    @field:Schema(description = "Os 4 últimos dígitos.", example = "4242")
    val last4: String,
    val expiryMonth: Int,
    val expiryYear: Int,
    @field:ExtensibleEnum
    @field:Schema(
        description =
            "`ACTIVE`, `REMOVED` (removido por quem opera) ou `PURGED` (expurgado pela retenção). A lista pode " +
                "crescer (`x-extensible-enum`).",
    )
    val status: CardTokenStatus,
    @field:Schema(description = "Quando o expurgo pela finalidade acontece; nulo sem prazo.", nullable = true)
    val purgeAfter: Instant?,
    val createdAt: Instant,
    @field:Schema(description = "Quando foi removido ou expurgado; nulo no ativo.", nullable = true)
    val endedAt: Instant?,
) {
    companion object {
        fun of(view: CardTokenView) =
            CardTokenResponse(
                view.id.value,
                view.brand,
                view.last4,
                view.expiryMonth,
                view.expiryYear,
                view.status,
                view.purgeAfter,
                view.createdAt,
                view.endedAt,
            )
    }
}

@Schema(description = "Um token de cartão na listagem da reserva: o titular só no ativo; nunca o token do provedor.")
data class CardTokenListItemResponse(
    val id: UUID,
    val brand: String,
    val last4: String,
    @field:Schema(description = "O titular; só no token `ACTIVE`.", nullable = true)
    val holderName: String?,
    val expiryMonth: Int,
    val expiryYear: Int,
    @field:ExtensibleEnum
    @field:Schema(description = "`ACTIVE`, `REMOVED` ou `PURGED`. A lista pode crescer (`x-extensible-enum`).")
    val status: CardTokenStatus,
    @field:Schema(description = "Quando o expurgo pela finalidade acontece; nulo sem prazo.", nullable = true)
    val purgeAfter: Instant?,
    val createdAt: Instant,
    @field:Schema(description = "Quando foi removido ou expurgado; nulo no ativo.", nullable = true)
    val endedAt: Instant?,
) {
    companion object {
        fun of(view: CardTokenView) =
            CardTokenListItemResponse(
                view.id.value,
                view.brand,
                view.last4,
                view.holderName.takeIf { view.status == CardTokenStatus.ACTIVE },
                view.expiryMonth,
                view.expiryYear,
                view.status,
                view.purgeAfter,
                view.createdAt,
                view.endedAt,
            )
    }
}

@Schema(description = "Os tokens de cartão da reserva, do mais novo ao mais antigo, em qualquer situação.")
data class CardTokensResponse(
    val items: List<CardTokenListItemResponse>,
)

/**
 * Lê o corpo do token sem a leniência do Jackson do projeto, no molde de `StrictCardResultBody`: campo desconhecido,
 * número onde se espera texto e texto ou decimal onde se espera inteiro são erro de formato **do campo** (`400
 * VALIDATION_FAILED`, sem repetir o valor). Campo ausente ou `null` fica sem valor (a validação o exige).
 */
internal class StrictCardTokenBody : ValueDeserializer<CardTokenRequest>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): CardTokenRequest {
        val body = context.readTree(parser)
        if (!body.isObject) {
            return context.handleUnexpectedToken(CardTokenRequest::class.java, parser) as CardTokenRequest
        }
        body.propertyNames().forEach { name ->
            if (name !in FIELDS) throw invalid(parser, name, "campo desconhecido")
        }
        return CardTokenRequest(
            token = body.field("token") { text(parser, it) },
            brand = body.field("brand") { text(parser, it) },
            last4 = body.field("last4") { text(parser, it) },
            holderName = body.field("holderName") { text(parser, it) },
            expiryMonth = body.field("expiryMonth") { integer(parser, it) },
            expiryYear = body.field("expiryYear") { integer(parser, it) },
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
            .from(parser, CardTokenRequest::class.java, "Campo inválido ($reason)")
            .also { it.prependPath(CardTokenRequest::class.java, field) }

    private companion object {
        val FIELDS = setOf("token", "brand", "last4", "holderName", "expiryMonth", "expiryYear")
    }
}
