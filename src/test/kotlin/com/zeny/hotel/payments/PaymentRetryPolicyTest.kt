package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * A política de retry dos pedidos ao provedor (D2 da E14 do M7, cópia da `FnrhRetryPolicy` pela H2): espera
 * `initialBackoff × 2^(n−1)` até [PaymentRetryPolicy.maxBackoff], com n = tentativas feitas.
 */
class PaymentRetryPolicyTest {
    private val policy = PaymentRetryPolicy()

    @Test
    fun `the defaults are those of the FNRH - 8 attempts, from 1 minute up to 1 hour`() {
        policy.maxAttempts shouldBe 8
        policy.initialBackoff shouldBe Duration.ofMinutes(1)
        policy.maxBackoff shouldBe Duration.ofHours(1)
    }

    @Test
    fun `the delay doubles from 1 minute and stops at 1 hour`() {
        (1..10).map { policy.delayAfter(it).toMinutes() } shouldBe listOf(1L, 2, 4, 8, 16, 32, 60, 60, 60, 60)
        policy.delayAfter(Int.MAX_VALUE) shouldBe Duration.ofHours(1)
        policy.delayAfter(0) shouldBe Duration.ofMinutes(1)
    }

    @Test
    fun `the delay follows the configured values`() {
        val custom = PaymentRetryPolicy(3, Duration.ofSeconds(10), Duration.ofSeconds(25))
        (1..4).map { custom.delayAfter(it).toSeconds() } shouldBe listOf(10L, 20, 25, 25)
    }
}
