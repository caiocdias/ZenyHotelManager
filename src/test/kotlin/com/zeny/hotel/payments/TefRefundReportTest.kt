package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.TERMINAL
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * O reporte do estorno TEF em duas fases (E25 do M7, Review Focus 3): o aprovado confirma a devolução pedida com um
 * `PaymentRefunded`; o recusado a falha com `TEF_REFUND_DECLINED`; o aprovado depois de a devolução falhar (vencida
 * ou recusada) é a divergência `REFUNDED_AFTER_FAILURE`, sem evento; o replay repete o resultado sem segundo efeito;
 * outros dados no mesmo par são `409`, outro valor `422`, e a devolução que não é estorno TEF, erro de programação.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class TefRefundReportTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = TefRefundReportTestSupport(payments, jdbc)
    private val terminal = support.terminal

    @Test
    fun `an approved report confirms the requested refund once, and its replay repeats RECORDED without effect`() {
        val refund = support.requested()
        val report = terminal.approved()

        payments.reportCardRefundResult(refund.refundId, report) shouldBe CardReportOutcome.RECORDED

        payments.refund(refund.refundId)?.status shouldBe RefundStatus.SUCCEEDED
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 1
        support.outcomes(refund.refundId) shouldBe listOf("RECORDED")
        support.reportTrail(refund.refundId) shouldBe listOf("payments.refund.card-report payments.tef-refund-report")

        payments.reportCardRefundResult(refund.refundId, report) shouldBe CardReportOutcome.RECORDED

        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 1
        support.outcomes(refund.refundId) shouldBe listOf("RECORDED")
    }

    @Test
    fun `a declined report fails the requested refund with TEF_REFUND_DECLINED, and a second decline writes nothing`() {
        val refund = support.requested()

        payments.reportCardRefundResult(refund.refundId, terminal.declined()) shouldBe CardReportOutcome.DECLINED

        support.refunds.status(refund.refundId) shouldBe "FAILED"
        support.refunds.failureCode(refund.refundId) shouldBe "TEF_REFUND_DECLINED"
        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 1
        support.outcomes(refund.refundId) shouldBe listOf("DECLINED")

        payments.reportCardRefundResult(refund.refundId, terminal.declined()) shouldBe CardReportOutcome.DECLINED

        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 1
        support.outcomes(refund.refundId) shouldBe listOf("DECLINED")
    }

    @Test
    fun `a declined report on a refund already confirmed writes nothing and the refund stays succeeded`() {
        val refund = support.requested()
        payments.reportCardRefundResult(refund.refundId, terminal.approved())

        payments.reportCardRefundResult(refund.refundId, terminal.declined()) shouldBe CardReportOutcome.DECLINED

        support.refunds.status(refund.refundId) shouldBe "SUCCEEDED"
        support.outcomes(refund.refundId) shouldBe listOf("RECORDED")
        support.events(PaymentRefundFailed::class.java, refund.refundId) shouldBe 0
    }

    @Test
    fun `an approved report after the job expired the refund is a REFUNDED_AFTER_FAILURE discrepancy, once`() {
        val refund = support.requested()
        val report = terminal.approved()
        clock.ahead(Duration.ofMinutes(16)) {
            expirations.expireTefRefund(refund.refundId) shouldBe true

            payments.reportCardRefundResult(refund.refundId, report) shouldBe CardReportOutcome.DISCREPANCY
            payments.reportCardRefundResult(refund.refundId, report) shouldBe CardReportOutcome.DISCREPANCY
        }

        support.refunds.status(refund.refundId) shouldBe "FAILED"
        support.refunds.failureCode(refund.refundId) shouldBe "TEF_REFUND_EXPIRED"
        support.outcomes(refund.refundId) shouldBe listOf("DISCREPANCY")
        support.discrepancies(refund.refundId) shouldBe 1
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 0
    }

    @Test
    fun `an approved report after the deadline but before the job runs still confirms the refund`() {
        val refund = support.requested()

        clock.ahead(Duration.ofMinutes(16)) {
            payments.reportCardRefundResult(refund.refundId, terminal.approved()) shouldBe CardReportOutcome.RECORDED
        }

        support.refunds.status(refund.refundId) shouldBe "SUCCEEDED"
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 1
    }

    @Test
    fun `an approved report after a decline is a REFUNDED_AFTER_FAILURE discrepancy without PaymentRefunded`() {
        val refund = support.requested()
        payments.reportCardRefundResult(refund.refundId, terminal.declined())

        payments.reportCardRefundResult(refund.refundId, terminal.approved()) shouldBe CardReportOutcome.DISCREPANCY

        support.refunds.status(refund.refundId) shouldBe "FAILED"
        support.outcomes(refund.refundId) shouldBe listOf("DECLINED", "DISCREPANCY")
        support.discrepancies(refund.refundId) shouldBe 1
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 0
    }

    @Test
    fun `an approved report with another NSU on a confirmed refund is recorded as DISCREPANCY with no other effect`() {
        val refund = support.requested()
        payments.reportCardRefundResult(refund.refundId, terminal.approved())

        payments.reportCardRefundResult(refund.refundId, terminal.approved()) shouldBe CardReportOutcome.DISCREPANCY

        support.refunds.status(refund.refundId) shouldBe "SUCCEEDED"
        support.outcomes(refund.refundId) shouldBe listOf("RECORDED", "DISCREPANCY")
        support.discrepancies(refund.refundId) shouldBe 0
        support.discrepancies(refund.refundId, "NOT_DONE_AFTER_SUCCESS") shouldBe 0
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 1
    }

    @Test
    fun `the same pair with other data, or for another refund, is CARD_REPORT_CONFLICT and nothing is written`() {
        val refund = support.requested()
        val nsu = terminal.newNsu()
        payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu))
        val other = support.requested()

        conflict { payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu, brand = "MASTER")) }
        conflict { payments.reportCardRefundResult(other.refundId, terminal.approved(nsu = nsu)) }
        conflict { payments.reportCardRefundResult(other.refundId, terminal.declined(nsu = nsu)) }

        support.rowsWithPair(TERMINAL, nsu) shouldBe 1
        support.outcomes(other.refundId) shouldBe emptyList()
        support.refunds.status(other.refundId) shouldBe "REQUESTED"
        support.events(PaymentRefunded::class.java, refund.refundId) shouldBe 1
    }

    @Test
    fun `another amount is CARD_AMOUNT_MISMATCH and nothing is written`() {
        val refund = support.requested()

        shouldThrow<BusinessRuleException> {
            payments.reportCardRefundResult(refund.refundId, terminal.approved(amount = "149.99"))
        }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH
        shouldThrow<BusinessRuleException> {
            payments.reportCardRefundResult(refund.refundId, terminal.declined(amount = "150.01"))
        }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH

        support.outcomes(refund.refundId) shouldBe emptyList()
        support.refunds.status(refund.refundId) shouldBe "REQUESTED"
    }

    @Test
    fun `the replay of a recorded report comes before the amount check`() {
        val refund = support.requested()
        val nsu = terminal.newNsu()
        payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu))

        conflict { payments.reportCardRefundResult(refund.refundId, terminal.approved(nsu = nsu, amount = "1.00")) }
        support.outcomes(refund.refundId) shouldBe listOf("RECORDED")
    }

    @Test
    fun `a refund that is not a TEF refund, or that does not exist, is a programming error`() {
        val pix = support.pixRefund()

        shouldThrow<IllegalArgumentException> { payments.reportCardRefundResult(pix, terminal.approved()) }
        shouldThrow<IllegalArgumentException> {
            payments.reportCardRefundResult(UuidV7.generate(), terminal.approved())
        }
        support.outcomes(pix) shouldBe emptyList()
        support.refunds.status(pix) shouldBe "REQUESTED"
    }

    private fun conflict(call: () -> Unit) {
        shouldThrow<ConflictException> { call() }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
    }
}

/**
 * O estorno TEF pedido com o TEF ligado e reportado depois de ele ser desligado (E25 do M7, m3 da revisão): o reporte
 * aprovado segue confirmando a devolução (`RECORDED`), como a intenção já criada segue aceitando o reporte da venda.
 */
@IntegrationTest
@TestPropertySource(properties = ["zeny.payments.tef.enabled=false"])
class TefRefundReportAfterSwitchOffTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = TefRefundReportTestSupport(payments, jdbc)

    @Test
    fun `an approved report of a refund requested before the switch-off is still RECORDED`() {
        val refund = requestedBeforeSwitchOff()

        payments.reportCardRefundResult(refund, support.terminal.approved()) shouldBe CardReportOutcome.RECORDED

        support.refunds.status(refund) shouldBe "SUCCEEDED"
        support.events(PaymentRefunded::class.java, refund) shouldBe 1
    }

    /** A venda TEF confirmada e o estorno pedido com o TEF ainda ligado, gravados direto no banco. */
    private fun requestedBeforeSwitchOff(): UUID {
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        val intent = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, succeeded_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), $AMOUNT, 'TEF', 'SUCCEEDED', :now,
                    :now, 0, :expires)
                """.trimIndent(),
            ).param("id", intent)
            .param("now", now)
            .param("expires", now.plusMinutes(15))
            .update()
        val refund = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, $AMOUNT, :reference, 'REQUESTED', :now, 0)
                """.trimIndent(),
            ).param("id", refund)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("now", now)
            .update()
        jdbc
            .sql("INSERT INTO payments.tef_refund (refund_id, expires_at, created_at) VALUES (:id, :expires, :now)")
            .param("id", refund)
            .param("expires", now.plusMinutes(15))
            .param("now", now)
            .update()
        return refund
    }
}
