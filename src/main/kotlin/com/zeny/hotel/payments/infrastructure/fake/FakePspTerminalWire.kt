@file:Suppress("TooManyFunctions") // um leitor por parte da order, todos do mesmo protocolo

package com.zeny.hotel.payments.infrastructure.fake

import com.zeny.hotel.payments.application.ProviderIds
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalOperationStatus
import com.zeny.hotel.payments.application.TerminalPayment
import com.zeny.hotel.payments.application.TerminalRefund
import com.zeny.hotel.payments.infrastructure.wire.TransactionPage
import com.zeny.hotel.payments.infrastructure.wire.count
import com.zeny.hotel.payments.infrastructure.wire.money
import com.zeny.hotel.payments.infrastructure.wire.text
import com.zeny.hotel.shared.CardNumbers
import tools.jackson.databind.JsonNode
import java.time.Instant

// O protocolo de orders do FAKE_PSP para o terminal (D3 da E18 do M7), no molde da API Orders de um adquirente Smart
// POS (docs/payments/provider-port-matrix.md): `POST /v1/orders`, `GET /v1/orders/{id}`,
// `GET /v1/orders?external_reference=`, `POST /v1/orders/{id}/cancel`, `POST /v1/orders/{id}/refund` (E24)
// e `POST /v1/orders/{id}/capture` (E26).
// Resposta ambígua, fora do formato ou incoerente é `null` (ou exceção dos tipos da porta), e o adaptador falha fechado
// (`UNKNOWN_OUTCOME`). O `card.first_digits` nunca é lido.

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
 * outra situação de pagamento a torna ambígua) é `APPROVED`; `refunded` com exatamente um pagamento `processed` ou
 * `refunded` e o reembolso dele processado, do valor inteiro do pagamento, é `REFUNDED` (E24 do M7); `failed` é
 * `DECLINED`; `canceled` e `expired` são `CANCELED`; `action_required` com `status_detail: waiting_capture`, o
 * `capture_mode: manual` ecoado e exatamente um pagamento `action_required`/`waiting_capture` é `AUTHORIZED` (a
 * pré-autorização, E23 do M7; o `capture_mode` ausente é `automatic`, e outro valor é ambíguo). Os reembolsos
 * (`transactions.refunds[]`): nenhum ou um, só com pagamento (em andamento ou recusado na `processed`; processado na
 * `refunded`). Qualquer outra situação (inclusive qualquer outro `action_required`), campo fora do formato, aprovada
 * sem pagamento, pagamento sem aprovada, mais de um reembolso ou reembolso fora do formato: `null`.
 */
@Suppress("ComplexCondition") // cada parte ambígua derruba a order
internal fun orderOf(tree: JsonNode?): TerminalOperationStatus? {
    val capture = tree?.let(::captureOf)
    val state = if (tree != null && capture != null) orderStateOf(tree, capture) else null
    val approval = if (tree != null && state != null) approvalOf(tree, state) else null
    val refunds = tree?.let(::refundsOf)
    return if (tree != null && capture != null && state != null && approval != null && refunds != null) {
        statusOf(tree, state, capture, approval.payment, refunds.refund)
    } else {
        null
    }
}

/** O `capture_mode` da order: ausente é `automatic`; `manual` é a pré-autorização; outro valor é ambíguo (`null`). */
private fun captureOf(tree: JsonNode): TerminalCaptureMode? {
    val field = tree.get("capture_mode")?.takeUnless { it.isNull } ?: return TerminalCaptureMode.AUTOMATIC
    return when (field.takeIf { it.isString }?.asString()) {
        "automatic" -> TerminalCaptureMode.AUTOMATIC
        "manual" -> TerminalCaptureMode.MANUAL
        else -> null
    }
}

/** O reembolso da order, se houver; o que é `null` aqui (e não [Refunds]) é ambíguo. */
private class Refunds(
    val refund: TerminalRefund?,
)

/** `transactions.refunds[]`: ausente ou vazio é nenhum; exatamente um que se entende; o resto é ambíguo. */
@Suppress("ReturnCount") // cada parte ambígua é uma saída
private fun refundsOf(tree: JsonNode): Refunds? {
    val refunds = tree.get("transactions")?.get("refunds")?.takeUnless { it.isNull } ?: return Refunds(null)
    val items = refunds.takeIf { it.isArray }?.values()?.toList() ?: return null
    return when (items.size) {
        0 -> Refunds(null)
        1 -> terminalRefundOf(items.single())?.let(::Refunds)
        else -> null
    }
}

/**
 * Um reembolso da order: o id (no formato de [ProviderIds.isTerminalRefundId], nunca com cara de número de cartão), o
 * `amount` e a situação (`processed` é devolvido; `in_process` e `pending`, em andamento; `failed` e `rejected`, não
 * feito); qualquer outra coisa é `null`.
 */
internal fun terminalRefundOf(item: JsonNode): TerminalRefund? {
    val id = item.text("id")?.takeIf(ProviderIds::isTerminalRefundId)
    val amount = money(item.text("amount"))
    val state =
        when (item.text("status")) {
            "processed" -> ProviderRefundState.REFUNDED
            "in_process", "pending" -> ProviderRefundState.PROCESSING
            "failed", "rejected" -> ProviderRefundState.NOT_DONE
            else -> null
        }
    return if (id == null || amount == null || state == null) null else TerminalRefund(id, amount, state)
}

/** O pagamento da order, quando aprovada; o que é `null` aqui (e não [Approval]) é ambíguo. */
private class Approval(
    val payment: TerminalPayment?,
)

private fun approvalOf(
    tree: JsonNode,
    state: TerminalOperationState,
): Approval? {
    val payments = paymentsOf(tree)
    return when {
        payments == null -> null
        state == TerminalOperationState.AUTHORIZED -> authorizedApprovalOf(payments)
        else -> settledApprovalOf(payments, state)
    }
}

private fun settledApprovalOf(
    payments: List<JsonNode>,
    state: TerminalOperationState,
): Approval? {
    val refunded = state == TerminalOperationState.REFUNDED
    // Na order reembolsada, o pagamento aprovado pode já vir `refunded`.
    val paidStates = if (refunded) REFUNDED_ORDER_PAID_STATES else APPROVED_ORDER_PAID_STATES
    val paid = payments.filter { it.text("status") in paidStates }
    // Numa order aprovada, além do único pagamento `processed`, só tentativas recusadas ou falhas não contam; qualquer
    // outra situação de pagamento (`in_process`, `refunded`, `action_required`, texto qualquer) é ambígua.
    val othersSettled = payments.all { it.text("status") in paidStates || it.text("status") in UNPAID_STATES }
    val withPayment = state == TerminalOperationState.APPROVED || refunded
    return when {
        withPayment && paid.size == 1 && othersSettled -> paymentOf(paid.single())?.let(::Approval)
        withPayment || paid.isNotEmpty() -> null
        else -> Approval(null)
    }
}

/** A order autorizada tem exatamente um pagamento, `action_required` com `waiting_capture`; o resto é ambíguo. */
private fun authorizedApprovalOf(payments: List<JsonNode>): Approval? =
    payments
        .singleOrNull()
        ?.takeIf { it.text("status") == "action_required" && it.text("status_detail") == WAITING_CAPTURE }
        ?.let(::paymentOf)
        ?.let(::Approval)

private const val WAITING_CAPTURE = "waiting_capture"

/** A situação do pagamento aprovado numa order `processed`. */
private val APPROVED_ORDER_PAID_STATES = setOf("processed")

/** A situação do pagamento aprovado numa order `refunded`: ainda `processed`, ou já `refunded`. */
private val REFUNDED_ORDER_PAID_STATES = setOf("processed", "refunded")

/** As tentativas que não contam numa order com pagamento: recusadas ou falhas. */
private val UNPAID_STATES = setOf("rejected", "failed")

@Suppress("ReturnCount") // cada campo ausente é uma saída
private fun statusOf(
    tree: JsonNode,
    state: TerminalOperationState,
    capture: TerminalCaptureMode,
    payment: TerminalPayment?,
    refund: TerminalRefund?,
): TerminalOperationStatus? {
    val id = tree.text("id") ?: return null
    val externalReference = tree.text("external_reference") ?: return null
    val terminalRef = tree.get("config")?.get("point")?.text("terminal_id") ?: return null
    val amount = money(tree.text("total_amount")) ?: return null
    // A order reembolsada devolveu o pagamento por inteiro: um reembolso de outro valor é ambíguo.
    if (state == TerminalOperationState.REFUNDED && refund?.amount != payment?.amount) return null
    // A pré-autorização ainda não capturada não tem o que reembolsar.
    if (state == TerminalOperationState.AUTHORIZED && refund != null) return null
    return TerminalOperationStatus(
        orderId = id,
        externalReference = externalReference,
        terminalRef = terminalRef,
        state = state,
        final = state != TerminalOperationState.PENDING && state != TerminalOperationState.AUTHORIZED,
        amount = amount,
        payment = payment,
        refund = refund,
        capture = capture,
    )
}

private fun orderStateOf(
    tree: JsonNode,
    capture: TerminalCaptureMode,
): TerminalOperationState? =
    when (tree.text("status")) {
        "created", "at_terminal" -> {
            TerminalOperationState.PENDING
        }

        "processed" -> {
            TerminalOperationState.APPROVED
        }

        "failed" -> {
            TerminalOperationState.DECLINED
        }

        "canceled", "expired" -> {
            TerminalOperationState.CANCELED
        }

        "refunded" -> {
            TerminalOperationState.REFUNDED
        }

        // A pré-autorização aprovada só existe com a captura manual ecoada; qualquer outro action_required é ambíguo.
        "action_required" -> {
            TerminalOperationState.AUTHORIZED.takeIf {
                capture == TerminalCaptureMode.MANUAL && tree.text("status_detail") == WAITING_CAPTURE
            }
        }

        else -> {
            null
        }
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

/** As situações da pesquisa de pagamentos que contam como recebidas no período: aprovadas, mesmo já estornadas. */
private val RECEIVED_STATUSES = setOf("approved", "refunded", "charged_back")

/**
 * A página que começa em [expectedOffset] da pesquisa de pagamentos por período (`GET /v1/payments/search`,
 * `range=date_approved`): `paging.total` e `paging.offset`, e `results[]`. Cada pagamento aprovado (`approved`,
 * `refunded` ou `charged_back`) vira uma transação com o `transaction_amount` original, o `date_approved` e o id
 * (nunca com cara de número de cartão); o `external_reference` é opcional. Os outros pagamentos (recusados, pendentes)
 * não são recebidos e ficam de fora sem leitura; um pagamento sem situação, ou um aprovado fora do formato, derruba a
 * página (`null`). O `card` nunca é lido.
 */
@Suppress("ReturnCount", "ComplexCondition") // cada campo fora do formato derruba a página
internal fun paymentsSearchPageOf(
    tree: JsonNode?,
    expectedOffset: Int,
    pageSize: Int,
): TransactionPage? {
    val paging = tree?.get("paging")
    val total = paging?.count("total")
    val results = tree?.get("results")?.takeIf { it.isArray }
    if (paging == null || results == null || total == null || paging.count("offset") != expectedOffset) return null
    val transactions =
        results.values().mapNotNull { item ->
            val status = item.text("status") ?: return null
            if (status in RECEIVED_STATUSES) receivedPaymentOf(item) ?: return null else null
        }
    return TransactionPage(transactions, (total + pageSize - 1) / pageSize)
}

private fun receivedPaymentOf(item: JsonNode): ProviderTransaction? {
    val id = item.text("id")?.takeIf { ProviderIds.isPaymentId(it) && !CardNumbers.looksLikeCardNumber(it) }
    val amount = money(item.text("transaction_amount"))
    val approvedAt = item.text("date_approved")?.let(Instant::parse)
    if (id == null || amount == null || approvedAt == null) return null
    return ProviderTransaction(
        kind = ProviderTransactionKind.CARD,
        reference = id,
        amount = amount,
        occurredAt = approvedAt,
        ourReference = item.text("external_reference")?.takeIf(ProviderTransaction::isOurReference),
    )
}
