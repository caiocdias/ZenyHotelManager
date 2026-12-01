package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalOperationStatus
import com.zeny.hotel.payments.application.TerminalPayment
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * Os invariantes de [TerminalOperationStatus] com a order de pré-autorização (E23 do M7): `AUTHORIZED` só com captura
 * manual, sempre com o pagamento e não final; as demais situações seguem como na E18.
 */
class TerminalOperationStatusTest {
    private val amount = Money.of(BigDecimal("50.00"))
    private val payment = TerminalPayment("PAY01J9ABCDEFG0123456", amount, "MASTER", "4321", "A1B2C3", Instant.now())

    private fun status(
        state: TerminalOperationState,
        final: Boolean,
        payment: TerminalPayment? = null,
        capture: TerminalCaptureMode = TerminalCaptureMode.AUTOMATIC,
    ) = TerminalOperationStatus(
        orderId = "ORD01J9ABCDEFG0123456789",
        externalReference = "abcdefghijklmnopqrstuvwxyzabcdef",
        terminalRef = "PAX_A910__SMARTPOS1234567890",
        state = state,
        final = final,
        amount = amount,
        payment = payment,
        capture = capture,
    )

    @Test
    fun `the capture mode defaults to automatic`() {
        status(TerminalOperationState.PENDING, false).capture shouldBe TerminalCaptureMode.AUTOMATIC
    }

    @Test
    fun `an authorized order is manual, has the payment and is not final`() {
        val ok = status(TerminalOperationState.AUTHORIZED, false, payment, TerminalCaptureMode.MANUAL)
        ok.final shouldBe false
        ok.payment shouldBe payment
    }

    @Test
    fun `an authorized order breaks without manual capture, without payment or final`() {
        shouldThrow<IllegalArgumentException> {
            status(TerminalOperationState.AUTHORIZED, false, payment, TerminalCaptureMode.AUTOMATIC)
        }
        shouldThrow<IllegalArgumentException> {
            status(TerminalOperationState.AUTHORIZED, false, null, TerminalCaptureMode.MANUAL)
        }
        shouldThrow<IllegalArgumentException> {
            status(TerminalOperationState.AUTHORIZED, true, payment, TerminalCaptureMode.MANUAL)
        }
    }

    @Test
    fun `a pending order stays not final and the other states stay final`() {
        shouldThrow<IllegalArgumentException> { status(TerminalOperationState.PENDING, true) }
        shouldThrow<IllegalArgumentException> { status(TerminalOperationState.CANCELED, false) }
        shouldThrow<IllegalArgumentException> { status(TerminalOperationState.APPROVED, false, payment) }
        status(TerminalOperationState.CANCELED, true, capture = TerminalCaptureMode.MANUAL).final shouldBe true
        status(TerminalOperationState.APPROVED, true, payment).final shouldBe true
    }
}
