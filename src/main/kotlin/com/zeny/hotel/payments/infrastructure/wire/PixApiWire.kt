// Uma função por campo lido, como no par SerproFnrhWire/SerproFnrhSupport da FNRH.
@file:Suppress("TooManyFunctions")

package com.zeny.hotel.payments.infrastructure.wire

import com.fasterxml.jackson.annotation.JsonProperty
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.PixPayment
import com.zeny.hotel.payments.application.ProviderIds
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.application.ProviderRefundStatus
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.Money
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant

// O fio da API Pix do BCB (`bacen/pix-api`; docs/payments/provider-port-matrix.md), comum ao FAKE_PSP e aos PSPs
// reais (o ITAU, E09): os corpos de `PUT /cob/{txid}` e `PUT /pix/{e2eid}/devolucao/{id}` e a leitura das respostas
// de cobrança, devolução e Pix recebidos. Nada daqui é a API da porta.

private val wireMapper: JsonMapper = JsonMapper.builder().build()

/** O valor da API Pix: até 10 dígitos, ponto e 2 casas (`150.00`). */
private val PIX_AMOUNT = Regex("^[0-9]{1,10}\\.[0-9]{2}$")

// ---- os corpos

/** `PUT /cob/{txid}`: a validade em segundos e o valor original. Sem devedor: nenhum dado pessoal sai. */
internal class ChargeBody(
    @get:JsonProperty("calendario") val calendar: Calendar,
    @get:JsonProperty("valor") val value: Value,
) {
    class Calendar(
        @get:JsonProperty("expiracao") val expiresInSeconds: Long,
    )

    class Value(
        @get:JsonProperty("original") val original: String,
    )
}

/** `PUT /pix/{e2eid}/devolucao/{id}`: o valor a devolver. */
internal class RefundBody(
    @get:JsonProperty("valor") val value: String,
)

internal fun jsonBytes(body: Any): ByteArray = wireMapper.writeValueAsBytes(body)

/** O valor no formato da API Pix (duas casas, ponto). */
internal fun pixAmount(amount: Money): String = amount.amount.toPlainString()

// ---- a leitura das respostas: `null` (ou exceção) é resposta ambígua ou incompleta, e o adaptador falha fechado

/** O JSON da resposta, ou `null` se o corpo está vazio ou não é JSON. */
internal fun readTree(bytes: ByteArray): JsonNode? =
    if (bytes.isEmpty()) {
        null
    } else {
        try {
            wireMapper.readTree(bytes)
        } catch (_: JacksonException) {
            null
        }
    }

internal fun JsonNode.text(field: String): String? =
    get(field)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }

internal fun money(text: String?): Money? = text?.takeIf(PIX_AMOUNT::matches)?.let { Money.of(BigDecimal(it)) }

/**
 * A cobrança da resposta: o `txid` tem de ser o pedido, a situação uma das quatro da API Pix e o valor presente. Paga
 * (`CONCLUIDA`), traz exatamente um item em `pix`, do mesmo `txid`; fora disso, nenhum.
 */
@Suppress("ReturnCount") // cada campo ausente ou ambíguo é uma saída
internal fun chargeOf(
    tree: JsonNode?,
    expectedTxid: String,
): PixChargeStatus? {
    if (tree == null || tree.text("txid") != expectedTxid) return null
    val state = chargeStateOf(tree.text("status")) ?: return null
    val amount = money(tree.get("valor")?.text("original")) ?: return null
    val items = tree.get("pix")?.takeUnless { it.isNull }
    if (items != null && !items.isArray) return null
    val payments = items?.values()?.toList().orEmpty()
    val payment =
        when {
            state != PixChargeState.COMPLETED && payments.isEmpty() -> null
            state == PixChargeState.COMPLETED && payments.size == 1 -> paymentOf(payments.single(), expectedTxid)
            else -> return null
        }
    if (state == PixChargeState.COMPLETED && payment == null) return null
    return PixChargeStatus(expectedTxid, state, amount, tree.text("pixCopiaECola"), payment)
}

private fun chargeStateOf(status: String?): PixChargeState? =
    when (status) {
        "ATIVA" -> PixChargeState.ACTIVE
        "CONCLUIDA" -> PixChargeState.COMPLETED
        "REMOVIDA_PELO_USUARIO_RECEBEDOR" -> PixChargeState.REMOVED_BY_RECEIVER
        "REMOVIDA_PELO_PSP" -> PixChargeState.REMOVED_BY_PROVIDER
        else -> null
    }

/** O pagamento de uma cobrança paga: o `endToEndId` (conferido pelo [PixPayment]), o `txid`, o valor e o horário. */
private fun paymentOf(
    item: JsonNode,
    expectedTxid: String,
): PixPayment? {
    if (item.text("txid") != expectedTxid) return null
    val endToEndId = item.text("endToEndId")
    val amount = money(item.text("valor"))
    val paidAt = item.text("horario")?.let(Instant::parse)
    return if (endToEndId != null && amount != null && paidAt != null) PixPayment(endToEndId, amount, paidAt) else null
}

/** A devolução da resposta: o `id` tem de ser o pedido, com `rtrId`, valor e uma das três situações da API Pix. */
internal fun refundOf(
    tree: JsonNode?,
    expectedRefundId: String,
): ProviderRefundStatus? {
    if (tree == null || tree.text("id") != expectedRefundId) return null
    val returnId = tree.text("rtrId")
    val amount = money(tree.text("valor"))
    val state =
        when (tree.text("status")) {
            "EM_PROCESSAMENTO" -> ProviderRefundState.PROCESSING
            "DEVOLVIDO" -> ProviderRefundState.REFUNDED
            "NAO_REALIZADO" -> ProviderRefundState.NOT_DONE
            else -> null
        }
    return if (returnId != null && amount != null && state != null) {
        ProviderRefundStatus(expectedRefundId, returnId, state, amount)
    } else {
        null
    }
}

// ---- as transações do período (E05): uma página por chamada; página fora do formato falha a leitura inteira

/** Uma página de transações lidas e o total de páginas que o provedor diz ter. */
internal class TransactionPage(
    val items: List<ProviderTransaction>,
    val pages: Int,
)

/** Um inteiro não negativo do JSON (`null` se ausente, não inteiro ou negativo). */
internal fun JsonNode.count(field: String): Int? = get(field)?.takeIf { it.isInt }?.intValue()?.takeIf { it >= 0 }

/**
 * A página [expectedPage] (a partir de 0) da consulta de Pix recebidos (`GET /pix?inicio=&fim=`, paginada por
 * `parametros.paginacao`): a página e o total de páginas, e cada item com `endToEndId` no padrão estrito, valor
 * positivo e horário; o `txid` falta ou é o do padrão do BCB (Pix direto na chave não tem `txid`). Qualquer item fora
 * disso derruba a página (`null`).
 */
@Suppress("ReturnCount", "ComplexCondition") // cada campo fora do formato derruba a página
internal fun pixPageOf(
    tree: JsonNode?,
    expectedPage: Int,
): TransactionPage? {
    val paging = tree?.get("parametros")?.get("paginacao")
    val pages = paging?.count("quantidadeDePaginas")
    val items = tree?.get("pix")?.takeIf { it.isArray }
    if (paging == null || items == null || pages == null || paging.count("paginaAtual") != expectedPage) return null
    val transactions = items.values().map { pixTransactionOf(it) ?: return null }
    return TransactionPage(transactions, pages)
}

private fun pixTransactionOf(item: JsonNode): ProviderTransaction? {
    val endToEndId = item.text("endToEndId")?.takeIf(PaymentIdentifiers::isEndToEndId)
    val amount = money(item.text("valor"))
    val at = item.text("horario")?.let(Instant::parse)
    if (endToEndId == null || amount == null || at == null) return null
    return ProviderTransaction(
        kind = ProviderTransactionKind.PIX,
        reference = endToEndId,
        amount = amount,
        occurredAt = at,
        ourReference = item.text("txid")?.takeIf(ProviderIds::isTxid),
    )
}
