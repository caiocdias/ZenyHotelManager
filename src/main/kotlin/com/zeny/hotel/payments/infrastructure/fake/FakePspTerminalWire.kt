package com.zeny.hotel.payments.infrastructure.fake

import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalOperationStatus
import com.zeny.hotel.payments.application.TerminalPayment
import tools.jackson.databind.JsonNode
import java.time.Instant

// O protocolo de orders do FAKE_PSP para o terminal (D3 da E18 do M7), no molde da API Orders de um adquirente Smart
// POS (docs/payments/provider-port-matrix.md): `POST /v1/orders`, `GET /v1/orders/{id}` e
// `GET /v1/orders?external_reference=`. Resposta ambígua, fora do formato ou incoerente é `null` (ou exceção dos
// tipos da porta), e o adaptador falha fechado (`UNKNOWN_OUTCOME`). O `card.first_digits` nunca é lido.

private val BRAND = Regex("^[A-Z][A-Z ]{0,19}$")
private val LAST4 = Regex("^[0-9]{4}$")

/** A resposta da busca (`{"data":[…]}`): cada order se entende inteira, ou nenhuma (a resposta falha fechado). */
@Suppress("ReturnCount") // cada order ambígua derruba a resposta inteira
internal fun ordersOf(tree: JsonNode?): List<TerminalOperationStatus>? {
    val data = tree?.get("data")?.takeIf { it.isArray } ?: return null
    return data.values().map { orderOf(it) ?: return null }
}

/**
 * A order da resposta, pela situação dela (mapeamento fechado): `created` e `at_terminal` são `PENDING` (um pagamento
 * recusado dentro dela não decide nada, mas um pagamento `processed` numa order não `processed` é ambíguo);
 * `processed` com exatamente um pagamento `processed` (tentativas anteriores recusadas ou falhas não contam; qualquer
 * outra situação de pagamento a torna ambígua) é `APPROVED`; `failed` é `DECLINED`; `canceled` e `expired`
 * são `CANCELED`. Qualquer outra situação (inclusive `refunded` e `action_required`), campo fora do formato,
 * aprovada sem pagamento ou pagamento sem aprovada: `null`.
 */
internal fun orderOf(tree: JsonNode?): TerminalOperationStatus? {
    val state = tree?.let { orderStateOf(it.text("status")) }
    val approval = if (tree != null && state != null) approvalOf(tree, state) else null
    return if (tree != null && state != null && approval != null) statusOf(tree, state, approval.payment) else null
}

/** O pagamento da order, quando aprovada; o que é `null` aqui (e não [Approval]) é ambíguo. */
private class Approval(
    val payment: TerminalPayment?,
)

private fun approvalOf(
    tree: JsonNode,
    state: TerminalOperationState,
): Approval? {
    val payments = paymentsOf(tree) ?: return null
    val processed = payments.filter { it.text("status") == "processed" }
    // Numa order aprovada, além do único pagamento `processed`, só tentativas recusadas ou falhas não contam; qualquer
    // outra situação de pagamento (`in_process`, `refunded`, `action_required`, texto qualquer) é ambígua.
    val othersSettled = payments.all { it.text("status") in APPROVED_ORDER_PAYMENT_STATES }
    val approved = state == TerminalOperationState.APPROVED
    return when {
        approved && processed.size == 1 && othersSettled -> paymentOf(processed.single())?.let(::Approval)
        approved || processed.isNotEmpty() -> null
        else -> Approval(null)
    }
}

/** As situações de pagamento aceitas numa order `processed`: o único aprovado e as tentativas recusadas ou falhas. */
private val APPROVED_ORDER_PAYMENT_STATES = setOf("processed", "rejected", "failed")

@Suppress("ReturnCount") // cada campo ausente é uma saída
private fun statusOf(
    tree: JsonNode,
    state: TerminalOperationState,
    payment: TerminalPayment?,
): TerminalOperationStatus? {
    val id = tree.text("id") ?: return null
    val externalReference = tree.text("external_reference") ?: return null
    val terminalRef = tree.get("config")?.get("point")?.text("terminal_id") ?: return null
    val amount = money(tree.text("total_amount")) ?: return null
    return TerminalOperationStatus(
        orderId = id,
        externalReference = externalReference,
        terminalRef = terminalRef,
        state = state,
        final = state != TerminalOperationState.PENDING,
        amount = amount,
        payment = payment,
    )
}

private fun orderStateOf(status: String?): TerminalOperationState? =
    when (status) {
        "created", "at_terminal" -> TerminalOperationState.PENDING
        "processed" -> TerminalOperationState.APPROVED
        "failed" -> TerminalOperationState.DECLINED
        "canceled", "expired" -> TerminalOperationState.CANCELED
        else -> null
    }

/** Os pagamentos da order (nenhum numa order recém-criada); `null` se `transactions.payments` não é uma lista. */
private fun paymentsOf(tree: JsonNode): List<JsonNode>? {
    val payments = tree.get("transactions")?.get("payments")?.takeUnless { it.isNull } ?: return emptyList()
    return payments.takeIf { it.isArray }?.values()?.toList()
}

/**
 * O pagamento aprovado: o id, o `amount` (nunca o `paid_amount`) e o horário; a bandeira, os 4 últimos e a autorização
 * normalizados para os formatos do M3, ou nulos. O `card.first_digits` nunca é lido.
 */
private fun paymentOf(item: JsonNode): TerminalPayment? {
    val id = item.text("id")
    val amount = money(item.text("amount"))
    val approvedAt = item.text("date_approved")?.let(Instant::parse)
    if (id == null || amount == null || approvedAt == null) return null
    return TerminalPayment(
        paymentId = id,
        amount = amount,
        brand =
            item
                .get("payment_method")
                ?.text("id")
                ?.uppercase()
                ?.replace('_', ' ')
                ?.takeIf(BRAND::matches),
        last4 = item.get("card")?.text("last_digits")?.takeIf(LAST4::matches),
        authorizationCode = item.text("authorization_code")?.uppercase()?.takeIf(TerminalPayment::isAuthorization),
        approvedAt = approvedAt,
    )
}
