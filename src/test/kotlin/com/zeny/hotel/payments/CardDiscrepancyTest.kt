package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O aprovado que chega com a intenção TEF já final (D3 da E03 do M7, Review Focus 1 e 3): `EXPIRED`, `FAILED` ou
 * `SUCCEEDED` por outro NSU viram `DISCREPANCY`, com a transação e a divergência `CARD_APPROVED_AFTER_FINAL` gravadas
 * uma vez, a intenção intacta e nenhum evento; o mesmo reporte de novo devolve a mesma e não grava outra linha. A
 * expiração e o reporte disputam a trava da intenção: o reporte depois da expiração nunca é `RECORDED`.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardDiscrepancyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = CardPaymentsTestSupport(payments, jdbc)

    @Test
    fun `an approval on an expired intent is a discrepancy, recorded once, with no event and the intent untouched`() {
        val intent = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(intent, ExpiryProof.ValidityPassed) shouldBe true
        val report = support.approved()

        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY

        assertDiscrepancyRecorded(intent, report)
        payments.intent(intent)?.status shouldBe PaymentIntentStatus.EXPIRED
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 0
        support.publications(PaymentFailed::class.java, intent) shouldBe 0
    }

    @Test
    fun `an approval on a declined intent is a discrepancy`() {
        val intent = support.intent()
        payments.reportCardResult(intent, support.declined()) shouldBe CardReportOutcome.DECLINED
        val failures = support.publications(PaymentFailed::class.java, intent)
        val report = support.approved()

        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY

        assertDiscrepancyRecorded(intent, report, transactions = 2)
        payments.intent(intent)?.status shouldBe PaymentIntentStatus.FAILED
        support.publications(PaymentFailed::class.java, intent) shouldBe failures
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 0
    }

    @Test
    fun `an approval of the pair already recorded as declined is a discrepancy on the declined transaction, once`() {
        val intent = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(intent, support.declined(nsu = nsu)) shouldBe CardReportOutcome.DECLINED
        val declined = payments.cardTransactions(intent).single()
        val failures = support.publications(PaymentFailed::class.java, intent)
        val approved = support.approved(nsu = nsu, amount = "149.00")

        payments.reportCardResult(intent, approved) shouldBe CardReportOutcome.DISCREPANCY
        payments.reportCardResult(intent, approved) shouldBe CardReportOutcome.DISCREPANCY
        payments.reportCardResult(intent, support.approved(nsu = nsu)) shouldBe CardReportOutcome.DISCREPANCY
        // A recusa repetida segue a recusa: o par é o mesmo.
        payments.reportCardResult(intent, support.declined(nsu = nsu)) shouldBe CardReportOutcome.DECLINED

        support.transactionCount(intent) shouldBe 1
        discrepancies(intent) shouldBe
            listOf(Row("CARD_APPROVED_AFTER_DECLINE", declined.id, Money.of("149.00"), null, null))
        payments.intent(intent)?.status shouldBe PaymentIntentStatus.FAILED
        support.publications(PaymentFailed::class.java, intent) shouldBe failures
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 0
    }

    @Test
    fun `an approval of a pair declined for another intent is still a conflict and records nothing`() {
        val first = support.intent()
        val nsu = support.newNsu()
        payments.reportCardResult(first, support.declined(nsu = nsu)) shouldBe CardReportOutcome.DECLINED
        val second = support.intent()

        val refused = runCatching { payments.reportCardResult(second, support.approved(nsu = nsu)) }.exceptionOrNull()

        (refused as com.zeny.hotel.shared.ConflictException).code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        discrepancies(first).shouldBeEmpty()
        discrepancies(second).shouldBeEmpty()
    }

    @Test
    fun `an approval with another NSU on an intent already recorded is a discrepancy, with no second payment`() {
        val intent = support.intent()
        payments.reportCardResult(intent, support.approved()) shouldBe CardReportOutcome.RECORDED
        val report = support.approved()

        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY

        assertDiscrepancyRecorded(intent, report, transactions = 2)
        payments.intent(intent)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
        payments
            .cardTransactions(intent)
            .map { it.outcome } shouldBe listOf(CardReportOutcome.RECORDED, CardReportOutcome.DISCREPANCY)
    }

    @Test
    fun `the same discrepant report again gives the same result and no other row`() {
        val intent = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(intent, ExpiryProof.ValidityPassed)
        val report = support.approved()
        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY

        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY
        payments.reportCardResult(intent, report) shouldBe CardReportOutcome.DISCREPANCY

        assertDiscrepancyRecorded(intent, report)
    }

    @Test
    fun `a discrepant pair cannot be reported for another intent`() {
        val first = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(first, ExpiryProof.ValidityPassed)
        val report = support.approved()
        payments.reportCardResult(first, report) shouldBe CardReportOutcome.DISCREPANCY
        val second = support.intent()

        val refused = runCatching { payments.reportCardResult(second, report) }.exceptionOrNull()

        (refused as com.zeny.hotel.shared.ConflictException).code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        support.transactionCount(second) shouldBe 0
        discrepancies(second).shouldBeEmpty()
    }

    @Test
    fun `an approval of another amount on a final intent is still refused and nothing is recorded`() {
        val intent = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(intent, ExpiryProof.ValidityPassed)

        val refused = runCatching { payments.reportCardResult(intent, support.approved(amount = "1.00")) }
        (refused.exceptionOrNull() as com.zeny.hotel.shared.BusinessRuleException).code shouldBe
            PaymentsErrorCodes.CARD_AMOUNT_MISMATCH

        support.transactionCount(intent) shouldBe 0
        discrepancies(intent).shouldBeEmpty()
    }

    @Test
    fun `a declined report on a final intent records no discrepancy`() {
        val intent = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(intent, ExpiryProof.ValidityPassed)

        payments.reportCardResult(intent, support.declined()) shouldBe CardReportOutcome.DECLINED

        support.transactionCount(intent) shouldBe 0
        discrepancies(intent).shouldBeEmpty()
    }

    @Test
    fun `the trail of the discrepant report carries no NSU nor authorization`() {
        val intent = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expirations.expire(intent, ExpiryProof.ValidityPassed)
        val report = support.approved(nsu = "NSUDISCREP01", authorization = "AUTHDISCREP")

        payments.reportCardResult(intent, report)

        val trail =
            jdbc
                .sql(
                    "SELECT CAST(after_state AS text) FROM audit.audit_entry " +
                        "WHERE action = 'payments.card.report' AND CAST(after_state AS text) LIKE :intent",
                ).param("intent", "%${intent.value}%")
                .query(String::class.java)
                .list()
                .filterNotNull()
        trail.shouldHaveSize(2)
        trail.forEach { it shouldNotContain "NSUDISCREP01" }
        trail.forEach { it shouldNotContain "AUTHDISCREP" }
        trail.any { it.contains("CARD_APPROVED_AFTER_FINAL") } shouldBe true
    }

    @Test
    fun `the expiration and the report race for the lock, and a report after the expiration is never recorded`() {
        repeat(ROUNDS) {
            val intent = support.intent(expiresIn = Duration.ofMinutes(1))
            clock.advance(Duration.ofMinutes(2))
            val report = support.approved()
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)

            val (expired, outcome) =
                try {
                    val expiring =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                expirations.expire(intent, ExpiryProof.ValidityPassed)
                            },
                        )
                    val reporting =
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                payments.reportCardResult(intent, report)
                            },
                        )
                    expiring.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to reporting.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    pool.shutdownNow()
                }

            support.transactionCount(intent) shouldBe 1
            if (outcome == CardReportOutcome.RECORDED) {
                // O reporte ganhou a trava: a intenção está paga e a expiração não a vence.
                expired shouldBe false
                payments.intent(intent)?.status shouldBe PaymentIntentStatus.SUCCEEDED
                support.publications(PaymentSucceeded::class.java, intent) shouldBe 1
                discrepancies(intent).shouldBeEmpty()
            } else {
                // A expiração ganhou: o aprovado que chega depois é a divergência, nunca um segundo estado de pago.
                outcome shouldBe CardReportOutcome.DISCREPANCY
                expired shouldBe true
                payments.intent(intent)?.status shouldBe PaymentIntentStatus.EXPIRED
                support.publications(PaymentSucceeded::class.java, intent) shouldBe 0
                discrepancies(intent).shouldHaveSize(1)
            }
        }
    }

    private fun assertDiscrepancyRecorded(
        intent: PaymentIntentId,
        report: CardReport,
        transactions: Int = 1,
    ) {
        val discrepant = payments.cardTransactions(intent).filter { it.outcome == CardReportOutcome.DISCREPANCY }
        support.transactionCount(intent) shouldBe transactions
        discrepant.shouldHaveSize(1)
        val transaction = discrepant.single()
        val rows = discrepancies(intent)
        assertSoftly {
            transaction.nsu shouldBe report.nsu
            transaction.result shouldBe CardResult.APPROVED
            rows.shouldHaveSize(1)
            rows.single().kind shouldBe ConfirmationDiscrepancyKind.CARD_APPROVED_AFTER_FINAL.name
            rows.single().cardTransactionId shouldBe transaction.id
            rows.single().amount shouldBe Money.of(report.amount.amount)
            rows.single().endToEndId.shouldBeNull()
            rows.single().refundId.shouldBeNull()
            rows.single().cardTransactionId.shouldNotBeNull()
        }
    }

    private data class Row(
        val kind: String,
        val cardTransactionId: UUID?,
        val amount: Money,
        val endToEndId: String?,
        val refundId: UUID?,
    )

    private fun discrepancies(intent: PaymentIntentId): List<Row> =
        jdbc
            .sql(
                "SELECT kind, card_transaction_id, observed_amount, observed_end_to_end_id, refund_id " +
                    "FROM payments.confirmation_discrepancy WHERE intent_id = :intent ORDER BY observed_at",
            ).param("intent", intent.value)
            .query { rs, _ ->
                Row(
                    rs.getString(1),
                    rs.getObject(2, UUID::class.java),
                    Money.of(rs.getBigDecimal(3)),
                    rs.getString(4),
                    rs.getObject(5, UUID::class.java),
                )
            }.list()

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
