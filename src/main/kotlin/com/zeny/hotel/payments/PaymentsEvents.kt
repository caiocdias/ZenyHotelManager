// Convenção do projeto (CLAUDE.md): os eventos de um módulo ficam em <Módulo>Events.kt, na raiz.
@file:Suppress("MatchingDeclarationName", "ktlint:standard:filename")

package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import java.time.Instant
import java.util.UUID

/**
 * A intenção [intentId] foi confirmada pelo provedor (SPEC §8.3: Pagamentos → Contas; H1 do M3, M3 E08). Publicado
 * pelo `payments` pelo outbox, na transação em que a intenção ficou `SUCCEEDED`: no provedor `MANUAL`, a mesma de quem
 * a iniciou. Leva a finalidade e o destino opacos ([purpose], [targetType], [targetId]), o valor, o provedor e a
 * referência dele; nada de dado de cartão nem de pessoa. Quem é dono do destino o escuta com um
 * `@ApplicationModuleListener` **idempotente** pelo [intentId] (o `billing` ignora a intenção cujo pagamento já
 * registrou; o evento pode ser entregue mais de uma vez).
 */
data class PaymentSucceeded(
    val intentId: UUID,
    val purpose: String,
    val targetType: String,
    val targetId: UUID,
    val amount: Money,
    val provider: String,
    val providerReference: String?,
    val succeededAt: Instant,
)

/**
 * A intenção [intentId] foi recusada pelo provedor (D2 da E01 do M7), com o [code] estável da falha (nunca o texto do
 * provedor). Publicado pelo `payments` pelo outbox, na transação em que a intenção ficou `FAILED`. Leva a finalidade e
 * o destino opacos, como [PaymentSucceeded]; nada de dado de cartão nem de pessoa. Sem consumidor ainda (SPEC §8.3).
 */
data class PaymentFailed(
    val intentId: UUID,
    val purpose: String,
    val targetType: String,
    val targetId: UUID,
    val code: String,
)

/**
 * A devolução [refundId] da intenção [intentId] foi confirmada pelo provedor (D3 da E01 do M7): [amount] é o valor
 * dela e [refundedTotal], a soma das devoluções confirmadas da intenção até aqui (igual ao valor da intenção, ela
 * está devolvida por inteiro); [refundedAt] é o instante da confirmação (D2 da E16 do M7). Publicado pelo `payments`
 * pelo outbox, na transação em que a devolução ficou `SUCCEEDED`, uma vez. Leva a finalidade e o destino opacos, como
 * [PaymentSucceeded]. Sem consumidor ainda (SPEC §8.3).
 */
data class PaymentRefunded(
    val intentId: UUID,
    val refundId: UUID,
    val purpose: String,
    val targetType: String,
    val targetId: UUID,
    val amount: Money,
    val refundedTotal: Money,
    val refundedAt: Instant,
)

/**
 * A devolução [refundId] da intenção [intentId], de [amount], foi recusada (D2 da E16 do M7), com o [code] estável da
 * falha (nunca o texto do provedor) e o instante [failedAt]: o valor volta ao disponível da intenção. Publicado pelo
 * `payments` pelo outbox, na transação em que a devolução ficou `FAILED`, uma vez. Leva a finalidade e o destino
 * opacos, como [PaymentSucceeded]; nada de dado de cartão nem de pessoa. Quem pediu a devolução sabe por ele que ela
 * terminou sem devolver nada (o `billing`, na E17). Sem consumidor ainda (SPEC §8.3).
 */
data class PaymentRefundFailed(
    val intentId: UUID,
    val refundId: UUID,
    val purpose: String,
    val targetType: String,
    val targetId: UUID,
    val amount: Money,
    val code: String,
    val failedAt: Instant,
)
