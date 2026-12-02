package com.zeny.hotel.billing

import com.zeny.hotel.billing.domain.DepositCaptureReceipt
import com.zeny.hotel.billing.domain.FolioDepositSettlementRules
import com.zeny.hotel.billing.domain.PlannedCapture
import com.zeny.hotel.billing.domain.PlannedRelease
import com.zeny.hotel.billing.domain.RefundablePixPayment
import com.zeny.hotel.billing.domain.SettlementDeposit
import com.zeny.hotel.billing.domain.SettlementRefundRequest
import com.zeny.hotel.shared.Money
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * O cálculo do acerto da caução por cartão antes do check-out (D2 e D3 da M7 E27): das cauções `AUTHORIZED`, por id
 * crescente, captura só o devido (limitado ao que ainda está pré-autorizado); as que sobram e seguram valor são
 * liberadas (pelo servidor no Smart POS, no terminal no TEF); o que as cauções não cobrem volta em `remaining`. E o
 * que segura o acerto: a caução `PENDING`, a captura ainda pendente ou "a alocar" e a liberação Smart POS pedida.
 */
class FolioDepositSettlementTest {
    private val first = CardAuthorizationRequestId(UUID.fromString("01900000-0000-7000-8000-000000000001"))
    private val second = CardAuthorizationRequestId(UUID.fromString("01900000-0000-7000-8000-000000000002"))

    private fun authorized(
        id: CardAuthorizationRequestId,
        amount: String,
        mode: CardMode = CardMode.TEF,
        captured: String = "0.00",
    ) = SettlementDeposit(
        id,
        mode,
        CardAuthorizationRequestStatus.AUTHORIZED,
        Money.of(amount),
        Money.of(captured),
        holdsValue = true,
    )

    @Test
    fun `a balance below the deposit captures only the balance and the payments module releases the rest`() {
        val plan = FolioDepositSettlementRules.plan(Money.of("300.00"), listOf(authorized(first, "500.00")))

        plan.captures shouldBe listOf(PlannedCapture(first, CardMode.TEF, Money.of("300.00")))
        plan.releases shouldBe emptyList()
        plan.remaining shouldBe Money.ZERO
    }

    @Test
    fun `a balance above the deposit captures the whole deposit and the rest is remaining`() {
        val plan = FolioDepositSettlementRules.plan(Money.of("700.00"), listOf(authorized(first, "500.00")))

        plan.captures shouldBe listOf(PlannedCapture(first, CardMode.TEF, Money.of("500.00")))
        plan.remaining shouldBe Money.of("200.00")
    }

    @Test
    fun `two deposits are captured by ascending id until the balance is covered`() {
        val plan =
            FolioDepositSettlementRules.plan(
                Money.of("300.00"),
                listOf(authorized(second, "500.00"), authorized(first, "200.00")),
            )

        plan.captures shouldBe
            listOf(
                PlannedCapture(first, CardMode.TEF, Money.of("200.00")),
                PlannedCapture(second, CardMode.TEF, Money.of("100.00")),
            )
        plan.releases shouldBe emptyList()
        plan.remaining shouldBe Money.ZERO
    }

    @Test
    fun `a deposit left after the balance is covered is released`() {
        val plan =
            FolioDepositSettlementRules.plan(
                Money.of("150.00"),
                listOf(authorized(first, "200.00"), authorized(second, "500.00", CardMode.SMART_POS)),
            )

        plan.captures shouldBe listOf(PlannedCapture(first, CardMode.TEF, Money.of("150.00")))
        plan.releases shouldBe
            listOf(PlannedRelease(second, CardMode.SMART_POS, DepositReleaseAction.SERVER_RELEASE))
    }

    @Test
    fun `a zero balance releases every deposit holding value, by the server in Smart POS and on the terminal in TEF`() {
        val expiredSmartPos =
            SettlementDeposit(
                second,
                CardMode.SMART_POS,
                CardAuthorizationRequestStatus.EXPIRED,
                Money.of("500.00"),
                Money.ZERO,
                holdsValue = true,
            )

        val plan = FolioDepositSettlementRules.plan(Money.ZERO, listOf(authorized(first, "500.00"), expiredSmartPos))

        plan.captures shouldBe emptyList()
        plan.releases shouldBe
            listOf(
                PlannedRelease(first, CardMode.TEF, DepositReleaseAction.TERMINAL_RELEASE),
                PlannedRelease(second, CardMode.SMART_POS, DepositReleaseAction.SERVER_RELEASE),
            )
        plan.remaining shouldBe Money.ZERO
    }

    @Test
    fun `a credit balance captures nothing, releases the deposits and keeps the credit in remaining`() {
        val plan = FolioDepositSettlementRules.plan(Money.of("-50.00"), listOf(authorized(first, "500.00")))

        plan.captures shouldBe emptyList()
        plan.releases shouldBe listOf(PlannedRelease(first, CardMode.TEF, DepositReleaseAction.TERMINAL_RELEASE))
        plan.remaining shouldBe Money.of("-50.00")
    }

    @Test
    fun `an amount already captured is not available again`() {
        val plan =
            FolioDepositSettlementRules.plan(
                Money.of("400.00"),
                listOf(authorized(first, "500.00", captured = "200.00")),
            )

        plan.captures shouldBe listOf(PlannedCapture(first, CardMode.TEF, Money.of("300.00")))
        plan.remaining shouldBe Money.of("100.00")
    }

    @Test
    fun `an expired TEF deposit is neither captured nor released`() {
        val expiredTef =
            SettlementDeposit(
                first,
                CardMode.TEF,
                CardAuthorizationRequestStatus.EXPIRED,
                Money.of("500.00"),
                Money.ZERO,
                holdsValue = false,
            )

        val plan = FolioDepositSettlementRules.plan(Money.of("300.00"), listOf(expiredTef))

        plan.captures shouldBe emptyList()
        plan.releases shouldBe emptyList()
        plan.remaining shouldBe Money.of("300.00")
    }

    // --- Em andamento -------------------------------------------------------------------------------------------

    @Test
    fun `a pending deposit, a pending or unallocated capture and a requested Smart POS release hold the settlement`() {
        val pendingCapture = ReceiptRequestId(UUID.randomUUID())
        val unallocated = ReceiptRequestId(UUID.randomUUID())
        val third = CardAuthorizationRequestId(UUID.randomUUID())
        val fourth = CardAuthorizationRequestId(UUID.randomUUID())
        val deposits =
            listOf(
                authorized(first, "500.00").copy(status = CardAuthorizationRequestStatus.PENDING),
                authorized(second, "500.00").copy(
                    captureReceipt =
                        DepositCaptureReceipt(
                            pendingCapture,
                            ReceiptRequestStatus.AWAITING_PAYMENT,
                            ReceiptChargeStatus.PENDING,
                        ),
                ),
                authorized(third, "500.00").copy(
                    status = CardAuthorizationRequestStatus.CAPTURED,
                    captureReceipt =
                        DepositCaptureReceipt(
                            unallocated,
                            ReceiptRequestStatus.UNALLOCATED,
                            ReceiptChargeStatus.SUCCEEDED,
                        ),
                ),
                authorized(fourth, "500.00", CardMode.SMART_POS).copy(releasePending = true),
            )

        val holds = FolioDepositSettlementRules.inProgress(deposits)

        holds.cardAuthorizationRequestIds shouldBe listOf(first, fourth)
        holds.receiptRequestIds shouldBe listOf(pendingCapture, unallocated)
        holds.refundRequestIds shouldBe emptyList()
        holds.isEmpty() shouldBe false
    }

    @Test
    fun `a declined, expired or recorded capture does not hold the settlement`() {
        val deposits =
            listOf(
                ReceiptChargeStatus.FAILED,
                ReceiptChargeStatus.EXPIRED,
            ).map {
                authorized(CardAuthorizationRequestId(UUID.randomUUID()), "500.00").copy(
                    captureReceipt =
                        DepositCaptureReceipt(
                            ReceiptRequestId(UUID.randomUUID()),
                            ReceiptRequestStatus.AWAITING_PAYMENT,
                            it,
                        ),
                )
            } +
                authorized(first, "500.00").copy(
                    status = CardAuthorizationRequestStatus.CAPTURED,
                    captureReceipt =
                        DepositCaptureReceipt(
                            ReceiptRequestId(UUID.randomUUID()),
                            ReceiptRequestStatus.RECORDED,
                            ReceiptChargeStatus.SUCCEEDED,
                        ),
                )

        FolioDepositSettlementRules.inProgress(deposits).isEmpty() shouldBe true
    }

    // --- Devolução do excedente Pix (D5) ------------------------------------------------------------------------

    private val older = PaymentId(UUID.fromString("01900000-0000-7000-8000-0000000000a1"))
    private val newer = PaymentId(UUID.fromString("01900000-0000-7000-8000-0000000000a2"))
    private val earlier = Instant.parse("2026-12-01T10:00:00Z")
    private val later = Instant.parse("2026-12-01T11:00:00Z")

    @Test
    fun `a credit is suggested back from the Pix payments, oldest first, up to each refundable`() {
        val plan =
            FolioDepositSettlementRules.plan(
                Money.of("-180.00"),
                emptyList(),
                listOf(
                    RefundablePixPayment(newer, Money.of("400.00"), later),
                    RefundablePixPayment(older, Money.of("100.00"), earlier),
                ),
            )

        plan.refundSuggestions shouldBe
            listOf(
                DepositRefundSuggestion(older, Money.of("100.00")),
                DepositRefundSuggestion(newer, Money.of("80.00")),
            )
        plan.remaining shouldBe Money.ZERO
    }

    @Test
    fun `a partially refundable Pix payment is suggested only up to its refundable`() {
        val plan =
            FolioDepositSettlementRules.plan(
                Money.of("-180.00"),
                emptyList(),
                listOf(
                    RefundablePixPayment(older, Money.of("30.00"), earlier),
                    RefundablePixPayment(newer, Money.of("100.00"), later),
                ),
            )

        plan.refundSuggestions shouldBe
            listOf(
                DepositRefundSuggestion(older, Money.of("30.00")),
                DepositRefundSuggestion(newer, Money.of("100.00")),
            )
        plan.remaining shouldBe Money.of("-50.00")
    }

    @Test
    fun `a credit paid only in cash suggests nothing and stays in remaining`() {
        val plan = FolioDepositSettlementRules.plan(Money.of("-180.00"), emptyList(), emptyList())

        plan.refundSuggestions shouldBe emptyList()
        plan.remaining shouldBe Money.of("-180.00")
    }

    @Test
    fun `a debit or zero balance suggests no refund`() {
        val pix = listOf(RefundablePixPayment(older, Money.of("100.00"), earlier))

        FolioDepositSettlementRules.plan(Money.of("50.00"), emptyList(), pix).refundSuggestions shouldBe emptyList()
        FolioDepositSettlementRules.plan(Money.ZERO, emptyList(), pix).refundSuggestions shouldBe emptyList()
    }

    @Test
    fun `a pending or unallocated Pix receipt and a refund in progress hold the settlement`() {
        val pendingPix = ReceiptRequestId(UUID.fromString("01900000-0000-7000-8000-0000000000b1"))
        val unallocatedPix = ReceiptRequestId(UUID.fromString("01900000-0000-7000-8000-0000000000b2"))
        val awaiting = RefundRequestId(UUID.fromString("01900000-0000-7000-8000-0000000000c1"))
        val unallocatedRefund = RefundRequestId(UUID.fromString("01900000-0000-7000-8000-0000000000c2"))
        val pixReceipts =
            listOf(
                DepositCaptureReceipt(pendingPix, ReceiptRequestStatus.AWAITING_PAYMENT, ReceiptChargeStatus.PENDING),
                DepositCaptureReceipt(unallocatedPix, ReceiptRequestStatus.UNALLOCATED, ReceiptChargeStatus.SUCCEEDED),
                DepositCaptureReceipt(
                    ReceiptRequestId(UUID.randomUUID()),
                    ReceiptRequestStatus.AWAITING_PAYMENT,
                    ReceiptChargeStatus.EXPIRED,
                ),
                DepositCaptureReceipt(
                    ReceiptRequestId(UUID.randomUUID()),
                    ReceiptRequestStatus.RECORDED,
                    ReceiptChargeStatus.SUCCEEDED,
                ),
            )
        val refunds =
            listOf(
                SettlementRefundRequest(awaiting, RefundRequestState.AWAITING_REFUND),
                SettlementRefundRequest(unallocatedRefund, RefundRequestState.UNALLOCATED),
                SettlementRefundRequest(RefundRequestId(UUID.randomUUID()), RefundRequestState.RECORDED),
                SettlementRefundRequest(RefundRequestId(UUID.randomUUID()), RefundRequestState.FAILED),
            )

        val holds = FolioDepositSettlementRules.inProgress(emptyList(), pixReceipts, refunds)

        holds.cardAuthorizationRequestIds shouldBe emptyList()
        holds.receiptRequestIds shouldBe listOf(pendingPix, unallocatedPix)
        holds.refundRequestIds shouldBe listOf(awaiting, unallocatedRefund)
    }
}
