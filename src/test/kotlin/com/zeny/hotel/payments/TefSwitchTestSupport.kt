package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.PaymentsProperties

/**
 * Liga ou desliga o cartão TEF (`zeny.payments.tef.enabled`) dentro de um teste, sem outro contexto: o recebimento TEF
 * nasce com o TEF ligado e o teste confere o que muda com ele desligado (E25 do M7, H14 c). A configuração é lida a
 * cada chamada; o valor anterior volta ao fim do [block].
 */
fun <T> PaymentsProperties.withTef(
    enabled: Boolean,
    block: () -> T,
): T {
    val field = PaymentsProperties::class.java.getDeclaredField("tef").apply { isAccessible = true }
    val before = tef
    field.set(this, before.copy(enabled = enabled))
    try {
        return block()
    } finally {
        field.set(this, before)
    }
}
