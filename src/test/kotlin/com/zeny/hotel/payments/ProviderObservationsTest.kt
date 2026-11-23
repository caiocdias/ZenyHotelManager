package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.PixPayment
import com.zeny.hotel.payments.application.ProviderObservation
import com.zeny.hotel.payments.application.ProviderObservations
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * A conversão única da cobrança do provedor em [ProviderObservation] (D2 da E01 do M7), sem Spring: pago dá `Paid` com
 * o `endToEndId` validado, ativo dá `StillPending`, removido dá `Failed` com código estável. Uma cobrança paga sem
 * pagamento, um pagamento numa cobrança não paga ou um `endToEndId` fora do padrão nem chegam a existir.
 */
class ProviderObservationsTest {
    private val txid = PaymentIdentifiers.newServerReference()
    private val amount = Money.of(BigDecimal("80.00"))
    private val paidAt = Instant.parse("2026-11-21T12:00:00Z")
    private val endToEndId = "E00000000202611211200ABCDEFGHIJK"

    private fun status(
        state: PixChargeState,
        payment: PixPayment? = null,
    ) = PixChargeStatus(txid, state, amount, null, payment)

    @Test
    fun `each charge state maps to one observation`() {
        ProviderObservations.fromCharge(
            status(PixChargeState.COMPLETED, PixPayment(endToEndId, amount, paidAt)),
        ) shouldBe
            ProviderObservation.Paid(amount, paidAt, endToEndId)
        ProviderObservations.fromCharge(status(PixChargeState.ACTIVE)) shouldBe ProviderObservation.StillPending
        ProviderObservations.fromCharge(status(PixChargeState.REMOVED_BY_RECEIVER)) shouldBe
            ProviderObservation.Failed("CHARGE_REMOVED_BY_RECEIVER")
        ProviderObservations.fromCharge(status(PixChargeState.REMOVED_BY_PROVIDER)) shouldBe
            ProviderObservation.Failed("CHARGE_REMOVED_BY_PROVIDER")
    }

    @Test
    fun `an inconsistent charge or an endToEndId out of the pattern cannot be built`() {
        shouldThrow<IllegalArgumentException> { status(PixChargeState.COMPLETED) }
        shouldThrow<IllegalArgumentException> { status(PixChargeState.ACTIVE, PixPayment(endToEndId, amount, paidAt)) }
        for (bad in listOf("E0000000020261121120ABCDEFGHIJKL", "e00000000202611211200ABCDEFGHIJK", "", "E1")) {
            shouldThrow<IllegalArgumentException> { PixPayment(bad, amount, paidAt) }
        }
        shouldThrow<IllegalArgumentException> { PixPayment(endToEndId, Money.ZERO, paidAt) }
        shouldThrow<IllegalArgumentException> { PixChargeStatus("curto", PixChargeState.ACTIVE, amount, null, null) }
    }
}
