package com.zeny.hotel.billing

import com.zeny.hotel.payments.RefundRequestStatus
import com.zeny.hotel.payments.RefundStatus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Os espelhos do `payments` no `billing` (E17 do M7, D4): o `RefundRequestService` converte a situação da devolução e a
 * do envio por `valueOf(name)`, então um valor novo no `payments` sem o espelho viraria `500` em toda leitura de
 * `/refund-requests`. Os dois espelhos têm exatamente os valores do original.
 */
class RefundRequestEnumMirrorTest {
    @Test
    fun `the provider status mirrors every refund status`() {
        RefundProviderStatus.entries.map { it.name } shouldBe RefundStatus.entries.map { it.name }
    }

    @Test
    fun `the sending mirrors every refund request status`() {
        RefundSending.entries.map { it.name } shouldBe RefundRequestStatus.entries.map { it.name }
    }
}
