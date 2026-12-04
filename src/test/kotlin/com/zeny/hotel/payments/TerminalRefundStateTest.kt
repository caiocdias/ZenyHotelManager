package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration

/**
 * A consulta pós-confirmação da E18 numa order reembolsada (E24 do M7, Review Focus 1): com uma devolução nossa do
 * mesmo valor, a intenção confirmada não fica segura nem ganha divergência; sem ela (reembolso feito fora do servidor),
 * fica segura `UNKNOWN_STATE`; a intenção não confirmada com a order reembolsada nunca confirma.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
class TerminalRefundStateTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val terminals = support.terminals

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a sale refunded by the server stays confirmed, not held and without discrepancy`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, Money.of(TerminalOperationTestSupport.AMOUNT))
        support.stubRefund(sale, 201, support.order(sale, "processed", refund()))
        payments.sendRefund(requested.refundId)
        support.stubOrder(sale, support.refundedOrder(sale))

        terminals.dueNow(sale.intentId)
        checks.check(sale.intentId) shouldBe TerminalCheckOutcome.AlreadyConfirmed

        val row = terminals.row(sale.intentId)
        row.heldReason shouldBe null
        row.lastState shouldBe "REFUNDED"
        row.lastFinal shouldBe true
        terminals.discrepancyKinds(sale.intentId).shouldBeEmpty()
        terminals.intent(sale.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        terminals.publications(sale.intentId) shouldBe 1
    }

    @Test
    fun `a sale refunded outside the server is held as unknown state`() {
        val sale = support.confirmedSale()
        support.stubOrder(sale, support.refundedOrder(sale))

        checks.check(sale.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        terminals.row(sale.intentId).heldReason shouldBe "UNKNOWN_STATE"
        terminals.intent(sale.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `an unconfirmed intent with the order refunded is never confirmed`() {
        val sent = terminals.sent()
        val paymentId = TerminalCheckTestSupport.newPaymentId()
        terminals.stubOrder(
            sent.orderId,
            support.order(sent, "refunded", paymentId, refund(status = "processed"), paymentStatus = "refunded"),
        )
        terminals.parkOthers(sent.intentId)

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

        terminals.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        terminals.row(sent.intentId).lastState shouldBe null
        terminals.cardTransactions(sent.intentId).shouldBeEmpty()
        terminals.publications(sent.intentId) shouldBe 0
    }

    @Test
    fun `an expired intent approved late and refunded at the terminal records the late approval once`() {
        val sent = terminals.sent(expiresIn = Duration.ofMinutes(1))
        terminals.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
        clock.advance(Duration.ofMinutes(4))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        val paymentId = TerminalCheckTestSupport.newPaymentId()
        terminals.stubOrder(
            sent.orderId,
            support.order(sent, "refunded", paymentId, refund(status = "processed"), paymentStatus = "refunded"),
        )
        terminals.parkOthers(sent.intentId)

        // E39 do M7 (a M-3 da E24): era a resposta que não se entende, sem rastro da aprovação.
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Discrepancy
        terminals.dueNow(sent.intentId)
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.NotApplicable

        terminals.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
        val sale = terminals.cardTransactions(sent.intentId).single()
        sale.outcome shouldBe CardReportOutcome.DISCREPANCY
        sale.providerPaymentId shouldBe paymentId
        val row = terminals.row(sent.intentId)
        row.heldReason shouldBe null
        row.lastFinal shouldBe true
        terminals.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
        terminals.publications(sent.intentId) shouldBe 0
    }
}
