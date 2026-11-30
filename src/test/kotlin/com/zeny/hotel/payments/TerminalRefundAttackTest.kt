package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.PROVIDER_REFUND_ID
import com.zeny.hotel.payments.TerminalRefundTestSupport.Companion.refund
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador ao estorno Smart POS (E24 do M7): valor a um centavo do confirmado, dois estornos simultâneos da
 * mesma venda, respostas malformadas ou fora do contrato do `POST /v1/orders/{id}/refund` (dois `refunds[]`, id com
 * cara de PAN, corpo que não é JSON, valor diferente) e a prova do `DISMISSED` com a marca pela order (aprovada sem
 * reembolso recusa a devolução; order que não se acha não prova nada).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do estorno; um ataque por teste
class TerminalRefundAttackTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired checks: TerminalOperationChecks,
    @Autowired private val refundChecks: RefundChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired private val events: RefundEvents,
) : FakePspIntegrationTest() {
    private val support = TerminalRefundTestSupport(payments, checks, jdbc, clock)
    private val total = Money.of(TerminalOperationTestSupport.AMOUNT)
    private val cent = Money.of("0.01")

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
    fun `an amount one cent above or below the confirmed total is refused without writing anything`() {
        val sale = support.confirmedSale()

        listOf(total - cent, total + cent).forEach { amount ->
            withClue(amount) {
                refusal { payments.requestRefund(sale.intentId, amount) } shouldBe
                    PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED.value
            }
        }
        support.refundCount(sale.intentId) shouldBe 0
        support.refundRequestCount(sale.intentId) shouldBe 0
    }

    @Test
    fun `two simultaneous refunds of the same sale record only one refund and one request`() {
        val sale = support.confirmedSale()
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val results =
            try {
                (1..2)
                    .map {
                        pool.submit<String> {
                            barrier.await(WAIT_S, TimeUnit.SECONDS)
                            try {
                                payments.requestRefund(sale.intentId, total).status.name
                            } catch (e: BusinessRuleException) {
                                e.code.value
                            }
                        }
                    }.map { it.get(WAIT_S, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        withClue(results) {
            results.count { it == RefundStatus.REQUESTED.name } shouldBe 1
            val refused = results.single { it != RefundStatus.REQUESTED.name }
            (
                refused in
                    setOf(
                        PaymentsErrorCodes.PAYMENT_REFUND_PARTIAL_NOT_SUPPORTED.value,
                        PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED.value,
                    )
            ) shouldBe true
        }
        support.refundCount(sale.intentId) shouldBe 1
        support.refundRequestCount(sale.intentId) shouldBe 1
    }

    @Test
    fun `a refund answer with two refunds is not taken as sent and keeps the refund requested`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        val reference = support.reference(requested.refundId)
        support.stubRefund(
            sale,
            201,
            support.order(sale, "processed", refund(id = "REFA"), refund(id = "REFB")),
        )

        payments.sendRefund(requested.refundId).requestStatus shouldNotBe RefundRequestStatus.SENT

        support.request(requested.refundId).remoteRef shouldNotBe "REFA"
        support.request(requested.refundId).remoteRef shouldNotBe "REFB"
        payments.refund(requested.refundId)?.status shouldBe RefundStatus.REQUESTED
        support.refundKeys(sale) shouldBe listOf(reference)
    }

    @Test
    fun `a refund answer whose refund id looks like a card number is not recorded anywhere`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        support.stubRefund(
            sale,
            201,
            support.order(sale, "processed", refund(id = TerminalCheckTestSupport.TEST_PAN)),
        )

        payments.sendRefund(requested.refundId).requestStatus shouldNotBe RefundRequestStatus.SENT

        listOf("payments.provider_request", "payments.refund", "payments.integration_call").forEach { table ->
            withClue(table) { support.terminals.rowsWithTestPan(table) shouldBe 0 }
        }
        payments.refund(requested.refundId)?.status shouldBe RefundStatus.REQUESTED
    }

    @Test
    fun `a refund answer that is not json or has another amount is not taken as sent`() {
        listOf<Pair<String, (TerminalRefundTestSupport.Sale) -> String>>(
            "não é json" to { _ -> "{not json" },
            "outro valor" to { sale -> support.order(sale, "processed", refund(amount = "1.00")) },
        ).forEach { (case, body) ->
            withClue(case) {
                val sale = support.confirmedSale()
                val requested = payments.requestRefund(sale.intentId, total)
                support.stubRefund(sale, 201, body(sale))

                payments.sendRefund(requested.refundId).requestStatus shouldNotBe RefundRequestStatus.SENT
                payments.refund(requested.refundId)?.status shouldBe RefundStatus.REQUESTED
                events.refundedCount(requested.refundId) shouldBe 0
                events.failedCount(requested.refundId) shouldBe 0
            }
        }
    }

    @Test
    fun `a dismissed request with the mark and the order approved without refund fails the refund once`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        dismissWithMark(requested.refundId)
        support.stubOrder(sale, support.order(sale, "processed"))

        refundChecks.check(requested.refundId) shouldBe RefundCheckOutcome.Failed
        refundChecks.check(requested.refundId) shouldBe RefundCheckOutcome.NotApplicable

        payments.refund(requested.refundId)?.status shouldBe RefundStatus.FAILED
        payments.refund(requested.refundId)?.failureCode shouldBe "REQUEST_DISMISSED"
        events.failedCount(requested.refundId) shouldBe 1
        support.refundKeys(sale) shouldBe emptyList()
    }

    @Test
    fun `a dismissed request with the mark and the order carrying our refund applies it`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        dismissWithMark(requested.refundId)
        support.stubOrder(sale, support.refundedOrder(sale))

        refundChecks.check(requested.refundId) shouldBe RefundCheckOutcome.Confirmed

        payments.refund(requested.refundId)?.status shouldBe RefundStatus.SUCCEEDED
        events.refundedCount(requested.refundId) shouldBe 1
    }

    @Test
    fun `a dismissed request with the mark whose order is not found proves nothing`() {
        val sale = support.confirmedSale()
        val requested = payments.requestRefund(sale.intentId, total)
        dismissWithMark(requested.refundId)
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${TerminalOperationTestSupport.ORDERS}/${sale.orderId}"))
                .willReturn(aResponse().withStatus(NOT_FOUND).withBody("{}")),
        )

        (refundChecks.check(requested.refundId) is RefundCheckOutcome.QueryFailed) shouldBe true

        payments.refund(requested.refundId)?.status shouldBe RefundStatus.REQUESTED
        events.failedCount(requested.refundId) shouldBe 0
        events.refundedCount(requested.refundId) shouldBe 0
    }

    @Test
    fun `the 409 refusal of one sale does not fail the refund of another sale`() {
        val first = support.confirmedSale()
        val second = support.confirmedSale()
        val refused = payments.requestRefund(first.intentId, total)
        val kept = payments.requestRefund(second.intentId, total)
        support.stubRefund(first, 409)
        support.stubRefund(second, 201, support.order(second, "processed", refund(status = "in_process")))

        payments.sendRefund(refused.refundId)
        payments.sendRefund(kept.refundId)
        support.stubOrder(second, support.order(second, "processed", refund(status = "in_process")))

        refundChecks.check(refused.refundId) shouldBe RefundCheckOutcome.Failed
        refundChecks.check(kept.refundId) shouldNotBe RefundCheckOutcome.Failed
        payments.refund(refused.refundId)?.status shouldBe RefundStatus.FAILED
        payments.refund(kept.refundId)?.status shouldBe RefundStatus.REQUESTED
        support.request(kept.refundId).remoteRef shouldBe PROVIDER_REFUND_ID
    }

    private fun dismissWithMark(refundId: UUID) {
        listOf(
            "status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME', in_flight = TRUE, " +
                "claimed_environment = 'HOMOLOGATION'",
            "status = 'DISMISSED'",
        ).forEach { change ->
            jdbc
                .sql("UPDATE payments.provider_request SET $change WHERE refund_id = :id")
                .param("id", refundId)
                .update() shouldBe 1
        }
    }

    private fun refusal(block: () -> Unit): String = shouldThrow<BusinessRuleException>(block).code.value

    private companion object {
        const val WAIT_S = 30L
        const val NOT_FOUND = 404
    }
}
