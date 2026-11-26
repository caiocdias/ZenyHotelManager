package com.zeny.hotel.billing

import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PixChargeRequestStatus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Ataque do testador de etapa aos espelhos do `payments` no `billing` (E15 do M7; lacuna da revisão final): o
 * `ReceiptRequestService` converte a situação da intenção e a do envio por `valueOf(name)`, então um valor novo no
 * `payments` sem o espelho viraria `500` em toda leitura de `/receipt-requests`. Os dois espelhos têm exatamente os
 * valores do original.
 */
class ReceiptRequestEnumMirrorTest {
    @Test
    fun `the charge status mirrors every payment intent status`() {
        ReceiptChargeStatus.entries.map { it.name } shouldBe PaymentIntentStatus.entries.map { it.name }
    }

    @Test
    fun `the charge sending mirrors every pix charge request status`() {
        ReceiptChargeSending.entries.map { it.name } shouldBe PixChargeRequestStatus.entries.map { it.name }
    }
}
