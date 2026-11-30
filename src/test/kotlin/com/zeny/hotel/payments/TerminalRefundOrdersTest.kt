package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.PROVIDER_REFUND_ID
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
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
 * O estorno da venda Smart POS pela [PaymentsApi] (E24 do M7, Review Focus 4 e 5): o pedido grava a devolução, a
 * cadência e o pedido `REFUND`, e o envio faz um só `POST /v1/orders/{id}/refund` com a referência da devolução; o
 * estorno parcial, o segundo estorno, a intenção não confirmada e a segura são recusados sem gravar nada; o `409` do
 * adquirente termina a devolução recusada, com o valor de volta ao disponível; o timeout de leitura se concilia pela
 * order, nunca com chave nova.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do estorno e do apoio
class TerminalRefundOrdersTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired checks: TerminalOperationChecks,
    @Autowired private val refundChecks: RefundChecks,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val events: RefundEvents,
) : FakePspIntegrationTest() {
    private val support = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val total = Money.of(TerminalOperationTestSupport.AMOUNT)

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
    fun `request and send of a confirmed sale make one refund POST with the reference of the refund`() {
        val sale = support.confirmedSale()

        val requested = payments.requestRefund(sale.intentId, total)

        requested.status shouldBe RefundStatus.REQUESTED
        requested.requestStatus shouldBe RefundRequestStatus.PENDING
        requested.amount shouldBe total
        val reference = support.reference(requested.refundId)
        support.stubRefund(sale, 201, support.order(sale, "processed", refund(status = "in_process")))

        val sent = payments.sendRefund(requested.refundId)

        sent.requestStatus shouldBe RefundRequestStatus.SENT
        sent.status shouldBe RefundStatus.REQUESTED
        support.refundKeys(sale) shouldBe listOf(reference)
        support.request(requested.refundId).remoteRef shouldBe PROVIDER_REFUND_ID
        payments.sendRefund(requested.refundId).requestStatus shouldBe RefundRequestStatus.SENT
        support.refundKeys(sale) shouldBe listOf(reference)
    }

    @Test
    fun `a partial or a second refund is refused without writing anything`() {
        val sale = support.confirmedSale()

        refusal { payments.requestRefund(sale.intentId, Money.of("10.00")) } shouldBe
            PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED.value
        support.refundCount(sale.intentId) shouldBe 0
        support.refundRequestCount(sale.intentId) shouldBe 0

        payments.requestRefund(sale.intentId, total)
        refusal { payments.requestRefund(sale.intentId, total) } shouldBe
            PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED.value
        support.refundCount(sale.intentId) shouldBe 1
        support.refundRequestCount(sale.intentId) shouldBe 1
    }

    @Test
    fun `an unconfirmed or held intent is refused without writing anything`() {
        val pending = support.terminals.sent()
        val heldPending = support.terminals.sent()
        support.hold(heldPending.intentId)
        val heldSale = support.confirmedSale()
        support.hold(heldSale.intentId)

        listOf(
            Triple("pendente", pending.intentId, PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED),
            Triple("pendente segura", heldPending.intentId, PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED),
            Triple("confirmada segura", heldSale.intentId, PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED),
        ).forEach { (case, intentId, code) ->
            withClue(case) {
                refusal { payments.requestRefund(intentId, total) } shouldBe code.value
                support.refundCount(intentId) shouldBe 0
                support.refundRequestCount(intentId) shouldBe 0
            }
        }
        FakePspTestServer.server
            .findAll(
                com.github.tomakehurst.wiremock.client.WireMock
                    .postRequestedFor(
                        com.github.tomakehurst.wiremock.client.WireMock
                            .urlMatching(".*/refund"),
                    ),
            ).size shouldBe 0
    }

    @Test
    fun `a 409 refusal fails the refund once, without querying, and frees the amount`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        val reference = support.reference(requested.refundId)
        support.stubRefund(sale, 409, "not json at all")

        payments.sendRefund(requested.refundId).requestStatus shouldBe RefundRequestStatus.SENT
        support.request(requested.refundId).remoteRef shouldBe reference

        FakePspTestServer.server.resetRequests()
        refundChecks.check(requested.refundId) shouldBe RefundCheckOutcome.Failed
        refundChecks.check(requested.refundId) shouldBe RefundCheckOutcome.NotApplicable

        support.terminals.queries(sale.orderId) shouldBe 0
        payments.refund(requested.refundId)?.status shouldBe RefundStatus.FAILED
        payments.refund(requested.refundId)?.failureCode shouldBe "PROVIDER_NOT_DONE"
        events.failedCount(requested.refundId) shouldBe 1
        events.refundedCount(requested.refundId) shouldBe 0
        payments.requestRefund(sale.intentId, total).status shouldBe RefundStatus.REQUESTED
    }

    @Test
    fun `a read timeout is reconciled by the refunds of the order, never with a new key`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        val reference = support.reference(requested.refundId)
        support.stubRefund(sale, 201, support.order(sale, "processed", refund()), delayMs = SLOW_MS)

        payments.sendRefund(requested.refundId).requestStatus shouldBe RefundRequestStatus.PENDING
        val pending = support.request(requested.refundId)
        pending.inFlight shouldBe true

        support.stubOrder(sale, support.order(sale, "processed", refund()))
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(PROVIDER_REFUND_ID)

        support.request(requested.refundId).status shouldBe "SENT"
        support.refundKeys(sale).toSet() shouldBe setOf(reference)
    }

    @Test
    fun `a read timeout whose order has no refund resends with the same key`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        val reference = support.reference(requested.refundId)
        support.stubRefund(sale, 201, support.order(sale, "processed", refund()), delayMs = SLOW_MS)
        payments.sendRefund(requested.refundId).requestStatus shouldBe RefundRequestStatus.PENDING
        val pending = support.request(requested.refundId)

        support.stubOrder(sale, support.order(sale, "processed"))
        support.stubRefund(sale, 201, support.order(sale, "processed", refund()))
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(PROVIDER_REFUND_ID)

        support.refundKeys(sale) shouldBe listOf(reference, reference)
    }

    private fun refusal(block: () -> Unit): String = shouldThrow<BusinessRuleException>(block).code.value

    private companion object {
        const val SLOW_MS = 4_000
    }
}
