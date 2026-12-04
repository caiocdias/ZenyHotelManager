package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.GeneratedWebhookSecret
import com.zeny.hotel.payments.application.PixCharge
import com.zeny.hotel.payments.application.PixChargeRecord
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.ProviderWriteResult
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.web.PaymentWebhookSecretResponse
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * O segredo do webhook e o copia-e-cola nunca aparecem no `toString` dos tipos que os carregam (Riscos da E02 do M7):
 * um log ou uma mensagem de exceção que interpole o objeto não os vaza.
 */
class PixSensitiveToStringTest {
    @Test
    fun `no type that carries the webhook secret or the copy-and-paste shows it in toString`() {
        val intentId = PaymentIntentId(UuidV7.generate())
        val txid = "a".repeat(TXID_LENGTH)
        val texts =
            listOf(
                "GeneratedWebhookSecret" to GeneratedWebhookSecret(SECRET, 1).toString(),
                "PaymentWebhookSecretResponse" to PaymentWebhookSecretResponse(SECRET).toString(),
                "PixCharge" to PixCharge(intentId, COPY, Instant.EPOCH).toString(),
                "PixChargeRecord" to
                    PixChargeRecord(UuidV7.generate(), txid, ProviderRequestStatus.SENT, COPY).toString(),
                "PixChargeView" to
                    PixChargeView(
                        intentId,
                        txid,
                        Money.of("10.00"),
                        Instant.EPOCH,
                        COPY,
                        PaymentIntentStatus.PENDING,
                        PixChargeRequestStatus.SENT,
                        held = false,
                    ).toString(),
                "ProviderWriteResult" to ProviderWriteResult(txid, COPY).toString(),
                "PixChargeStatus" to
                    PixChargeStatus(txid, PixChargeState.ACTIVE, Money.of("10.00"), COPY, null).toString(),
            )

        assertSoftly {
            texts.forEach { (type, text) ->
                withClue(type) {
                    text shouldNotContain SECRET_BODY
                    text shouldNotContain COPY_BODY
                }
            }
        }
    }

    private companion object {
        const val TXID_LENGTH = 32
        const val SECRET_BODY = "SegredoDeTesteNaoReal0123456789abcdefghijk"
        const val SECRET = "zpw_$SECRET_BODY"
        const val COPY_BODY = "CopiaEColaDeTeste7781"
        const val COPY = "00020126$COPY_BODY"
    }
}
