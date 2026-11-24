package com.zeny.hotel.payments.domain

import java.time.Duration

/**
 * A política de retry dos pedidos ao provedor de pagamento (D2 da E14 do M7; cópia da `FnrhRetryPolicy`, sem extração
 * para o `shared` pela H2): espera `initialBackoff × 2^(n−1)` até [maxBackoff], onde n é o número de tentativas já
 * feitas, e a [maxAttempts]-ésima tentativa com falha temporária esgota o pedido (`FAILED`).
 */
data class PaymentRetryPolicy(
    val maxAttempts: Int = 8,
    val initialBackoff: Duration = Duration.ofMinutes(1),
    val maxBackoff: Duration = Duration.ofHours(1),
) {
    /** A espera até a próxima tentativa, depois de [attempts] tentativas feitas (a partir de 1). */
    fun delayAfter(attempts: Int): Duration {
        val doublings = (attempts - 1).coerceIn(0, MAX_DOUBLINGS)
        val delay = initialBackoff.multipliedBy(1L shl doublings)
        return if (delay > maxBackoff) maxBackoff else delay
    }

    private companion object {
        /** Evita estouro do deslocamento: 2^20 minutos já passa de qualquer teto razoável. */
        const val MAX_DOUBLINGS = 20
    }
}
