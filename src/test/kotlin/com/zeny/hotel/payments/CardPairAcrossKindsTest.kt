package com.zeny.hotel.payments

import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * Um terminal e um NSU são uma operação só no terminal (E19 do M7): o par já gravado num tipo (venda, captura,
 * pré-autorização ou liberação) reportado em outro é `409 CARD_REPORT_CONFLICT`, sem gravar nada (pelo contrato, o
 * cliente não desfaz no terminal). O replay exato no mesmo tipo segue idempotente.
 */
@IntegrationTest
class CardPairAcrossKindsTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `a sale pair reported as a capture is a conflict and the capture stays pending`() {
        val nsu = recordedSale()
        val id = support.authorized("500.00")
        val capture = support.capture(id, "300.00")

        conflict { payments.reportCardResult(capture, terminal.approved(nsu = nsu, amount = "300.00")) }

        payments.intent(capture)?.status shouldBe PaymentIntentStatus.PENDING
        terminal.transactionCount(capture) shouldBe 0
        terminal.publications(PaymentSucceeded::class.java, capture) shouldBe 0
        support.statusOf(id) shouldBe "AUTHORIZED"
    }

    @Test
    fun `a capture pair reported as a sale is a conflict and the sale stays pending`() {
        val id = support.authorized("500.00")
        val capture = support.capture(id, "300.00")
        val nsu = terminal.newNsu()
        payments.reportCardResult(capture, terminal.approved(nsu = nsu, amount = "300.00"))
        val sale = terminal.intent("300.00")

        conflict { payments.reportCardResult(sale, terminal.approved(nsu = nsu, amount = "300.00")) }
        conflict { payments.reportCardResult(sale, terminal.declined(nsu = nsu, amount = "300.00")) }

        payments.intent(sale)?.status shouldBe PaymentIntentStatus.PENDING
        terminal.transactionCount(sale) shouldBe 0
        terminal.publications(PaymentSucceeded::class.java, sale) shouldBe 0
    }

    @Test
    fun `a pre-authorization pair reported as a sale or as a capture is a conflict`() {
        val id = support.start("500.00")
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(id, terminal.approved(nsu = nsu, amount = "500.00"))
        val sale = terminal.intent("500.00")
        val capture = support.capture(id, "500.00")

        conflict { payments.reportCardResult(sale, terminal.approved(nsu = nsu, amount = "500.00")) }
        conflict { payments.reportCardResult(capture, terminal.approved(nsu = nsu, amount = "500.00")) }

        terminal.transactionCount(sale) + terminal.transactionCount(capture) shouldBe 0
        support.statusOf(id) shouldBe "AUTHORIZED"
    }

    @Test
    fun `a sale or capture pair reported as a pre-authorization or as a release is a conflict`() {
        val nsu = recordedSale()
        val pending = support.start("150.00")
        val authorized = support.authorized("150.00")

        conflict { payments.reportCardAuthorizationResult(pending, terminal.approved(nsu = nsu, amount = "150.00")) }
        conflict {
            payments.reportCardAuthorizationRelease(
                authorized,
                terminal.approved(nsu = nsu, amount = "150.00"),
            )
        }

        support.statusOf(pending) shouldBe "PENDING"
        support.reportRows(pending) shouldBe 0
        support.statusOf(authorized) shouldBe "AUTHORIZED"
        support.releaseOutcomes(authorized) shouldBe emptyList()
    }

    @Test
    fun `the pre-authorization pair reported as a release, and the release pair as a pre-authorization, conflict`() {
        val id = support.start("500.00")
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(id, terminal.approved(nsu = nsu, amount = "500.00"))

        conflict { payments.reportCardAuthorizationRelease(id, terminal.approved(nsu = nsu, amount = "500.00")) }
        support.statusOf(id) shouldBe "AUTHORIZED"
        support.releaseOutcomes(id) shouldBe emptyList()

        val released = support.authorized("500.00")
        val releaseNsu = terminal.newNsu()
        payments.reportCardAuthorizationRelease(released, terminal.approved(nsu = releaseNsu, amount = "500.00"))
        val other = support.start("500.00")
        conflict {
            payments.reportCardAuthorizationResult(other, terminal.approved(nsu = releaseNsu, amount = "500.00"))
        }
        support.statusOf(other) shouldBe "PENDING"
        support.reportRows(other) shouldBe 0
    }

    @Test
    fun `the exact replay in the same kind is still idempotent`() {
        val id = support.start("500.00")
        val report = terminal.approved(amount = "500.00")
        payments.reportCardAuthorizationResult(id, report)
        val release = terminal.approved(amount = "500.00")
        payments.reportCardAuthorizationRelease(id, release)

        payments.reportCardAuthorizationResult(id, report) shouldBe CardReportOutcome.RECORDED
        payments.reportCardAuthorizationRelease(id, release) shouldBe CardReportOutcome.RECORDED
        support.reportRows(id) shouldBe 2
    }

    /** Uma venda aprovada e gravada; devolve o NSU dela. */
    private fun recordedSale(): String {
        val nsu = terminal.newNsu()
        payments.reportCardResult(terminal.intent(), terminal.approved(nsu = nsu)) shouldBe CardReportOutcome.RECORDED
        return nsu
    }

    private fun conflict(call: () -> Unit) {
        shouldThrow<ConflictException> { call() }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
    }
}
