package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Os parâmetros do envio dos pedidos ao provedor (`zeny.payments.requests`, E14 do M7) recusam no boot o que quebraria
 * a garantia da tomada ou desligaria o envio em silêncio: margem negativa, lote ou tentativas não positivos, backoff
 * não positivo e teto abaixo da espera inicial.
 */
class PaymentsRequestsPropertiesTest {
    @Test
    fun `the defaults and the limits themselves are accepted`() {
        PaymentsProperties.Requests().claimMargin shouldBe Duration.ofSeconds(10)
        PaymentsProperties
            .Requests(
                claimMargin = Duration.ZERO,
                batchSize = 1,
                maxAttempts = 1,
                initialBackoff = Duration.ofSeconds(1),
                maxBackoff = Duration.ofSeconds(1),
            ).batchSize shouldBe 1
    }

    @Test
    fun `values that break the claim deadline or silence the sending are refused`() {
        val invalid: Map<String, () -> PaymentsProperties.Requests> =
            mapOf(
                "claim-margin negativo" to { PaymentsProperties.Requests(claimMargin = Duration.ofSeconds(-1)) },
                "batch-size zero" to { PaymentsProperties.Requests(batchSize = 0) },
                "batch-size negativo" to { PaymentsProperties.Requests(batchSize = -5) },
                "max-attempts zero" to { PaymentsProperties.Requests(maxAttempts = 0) },
                "initial-backoff zero" to { PaymentsProperties.Requests(initialBackoff = Duration.ZERO) },
                "max-backoff negativo" to { PaymentsProperties.Requests(maxBackoff = Duration.ofMinutes(-1)) },
                "max-backoff abaixo do inicial" to {
                    PaymentsProperties.Requests(
                        initialBackoff = Duration.ofMinutes(2),
                        maxBackoff = Duration.ofMinutes(1),
                    )
                },
            )
        for ((case, build) in invalid) {
            withClue(case) { shouldThrow<IllegalArgumentException> { build() } }
        }
    }
}
