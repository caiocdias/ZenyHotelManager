package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardAuthorizationTestSupport.Companion.CAPTURE_PURPOSE
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/**
 * A captura da pré-autorização TEF (E19 do M7): a intenção de captura ligada a ela, o reporte aprovado que confirma o
 * capturado e libera a sobra, o recusado que deixa capturar de novo, o aprovado depois de a intenção vencer
 * (divergência) e as recusas do início, na ordem do contrato.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardCaptureTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val job: TefExpiryJob,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `a partial capture confirms the captured amount and releases the rest`() {
        val id = support.authorized("500.00")

        val view = payments.startCardCapture(id, Money.of("300.00"), CAPTURE_PURPOSE)

        view.status shouldBe PaymentIntentStatus.PENDING
        view.mode shouldBe CardMode.TEF
        view.amount shouldBe Money.of("300.00")
        val intent = payments.intent(view.intentId).shouldNotBeNull()
        intent.provider shouldBe PaymentProviderCode.TEF
        intent.purpose shouldBe CAPTURE_PURPOSE
        intent.target shouldBe payments.cardAuthorization(id)?.target
        view.expiresAt shouldBe intent.createdAt + properties.tef.intentValidity
        payments.cardAuthorization(id)?.captureIntentId shouldBe view.intentId

        payments.reportCardResult(view.intentId, terminal.approved(amount = "300.00")) shouldBe
            CardReportOutcome.RECORDED

        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        terminal.publications(PaymentSucceeded::class.java, view.intentId) shouldBe 1
        val captured = payments.cardAuthorization(id).shouldNotBeNull()
        captured.status shouldBe CardAuthorizationStatus.CAPTURED
        captured.capturedAmount shouldBe Money.of("300.00")
        captured.releasedAmount shouldBe Money.of("200.00")
        support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
        support.transactionKinds(view.intentId) shouldBe listOf("CAPTURE")
    }

    @Test
    fun `a total capture releases nothing`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "500.00")

        payments.reportCardResult(intent, terminal.approved(amount = "500.00")) shouldBe CardReportOutcome.RECORDED

        support.statusOf(id) shouldBe "CAPTURED"
        support.capturedAndReleased(id) shouldBe ("500.00" to "0.00")
    }

    @Test
    fun `the start refusals come in the contract order and write nothing`() {
        shouldThrow<IllegalArgumentException> {
            payments.startCardCapture(CardAuthorizationId.new(), Money.of("1.00"), CAPTURE_PURPOSE)
        }
        val id = support.authorized("500.00")

        listOf("0.00", "-1.00").forEach { amount ->
            shouldThrow<InvalidInputException> { support.capture(id, amount) }.code shouldBe
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        }
        shouldThrow<BusinessRuleException> { support.capture(id, "500.01") }.code shouldBe
            PaymentsErrorCodes.CARD_CAPTURE_EXCEEDS_AUTHORIZED
        support.captureIntents(id) shouldBe 0

        support.capture(id, "100.00")
        shouldThrow<ConflictException> { support.capture(id, "600.00") }.code shouldBe
            PaymentsErrorCodes.CARD_CAPTURE_IN_PROGRESS
        support.captureIntents(id) shouldBe 1
    }

    @Test
    fun `an authorization that is not AUTHORIZED is CARD_AUTHORIZATION_NOT_ACTIVE`() {
        val pending = support.start("500.00")
        val declined = support.start("500.00")
        payments.reportCardAuthorizationResult(declined, terminal.declined(amount = "500.00"))
        val captured = support.authorized("500.00")
        payments.reportCardResult(support.capture(captured, "500.00"), terminal.approved(amount = "500.00"))
        val released = support.authorized("500.00")
        payments.reportCardAuthorizationRelease(released, terminal.approved(amount = "500.00"))

        listOf(pending, declined, captured, released).forEach { id ->
            shouldThrow<ConflictException> { support.capture(id, "600.00") }.code shouldBe
                PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
        }
        support.captureIntents(pending) + support.captureIntents(declined) + support.captureIntents(released) shouldBe 0
        support.captureIntents(captured) shouldBe 1
    }

    @Test
    fun `an authorization past its validity or expired by the job is CARD_AUTHORIZATION_EXPIRED`() {
        val stale = support.authorized("500.00")
        val unreported = support.start("500.00", Duration.ofMinutes(1))
        clock.ahead(properties.tef.preAuthorizationValidity + Duration.ofMinutes(1)) {
            job.run()

            payments.cardAuthorization(stale)?.status shouldBe CardAuthorizationStatus.EXPIRED
            support.statusOf(stale) shouldBe "AUTHORIZED"
            support.statusOf(unreported) shouldBe "EXPIRED"
            listOf(stale, unreported).forEach { id ->
                shouldThrow<BusinessRuleException> { support.capture(id, "600.00") }.code shouldBe
                    PaymentsErrorCodes.CARD_AUTHORIZATION_EXPIRED
                shouldThrow<InvalidInputException> { support.capture(id, "0.00") }.code shouldBe
                    PaymentsErrorCodes.PAYMENT_INTENT_INVALID
                support.captureIntents(id) shouldBe 0
            }
        }
    }

    @Test
    fun `a declined capture fails the intent, keeps the authorization and allows a new capture`() {
        val id = support.authorized("500.00")
        val first = support.capture(id, "300.00")

        payments.reportCardResult(first, terminal.declined(amount = "300.00")) shouldBe CardReportOutcome.DECLINED

        payments.intent(first)?.status shouldBe PaymentIntentStatus.FAILED
        support.statusOf(id) shouldBe "AUTHORIZED"
        support.capturedAndReleased(id) shouldBe ("0.00" to "0.00")
        val second = support.capture(id, "250.00")
        payments.cardAuthorization(id)?.captureIntentId shouldBe second
        payments.reportCardResult(second, terminal.approved(amount = "250.00")) shouldBe CardReportOutcome.RECORDED
        support.capturedAndReleased(id) shouldBe ("250.00" to "250.00")
    }

    @Test
    fun `an approved capture after its intent expired is a discrepancy and the authorization stays intact`() {
        val id = support.authorized("500.00")
        val late = support.capture(id, "300.00")
        clock.ahead(properties.tef.intentValidity + Duration.ofMinutes(1)) {
            job.run()
            payments.intent(late)?.status shouldBe PaymentIntentStatus.EXPIRED

            payments.reportCardResult(late, terminal.approved(amount = "300.00")) shouldBe CardReportOutcome.DISCREPANCY

            discrepancies(late) shouldBe 1
            terminal.publications(PaymentSucceeded::class.java, late) shouldBe 0
            support.statusOf(id) shouldBe "AUTHORIZED"
            support.capturedAndReleased(id) shouldBe ("0.00" to "0.00")
            support.transactionKinds(late) shouldBe listOf("CAPTURE")
            val again = support.capture(id, "300.00")
            payments.reportCardResult(again, terminal.approved(amount = "300.00")) shouldBe CardReportOutcome.RECORDED
            support.statusOf(id) shouldBe "CAPTURED"
        }
    }

    @Test
    fun `the capture report is idempotent by terminal, NSU and CAPTURE, and other data is a conflict`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "300.00")
        val nsu = terminal.newNsu()
        val report = terminal.approved(nsu = nsu, amount = "300.00")

        repeat(2) { payments.reportCardResult(intent, report) shouldBe CardReportOutcome.RECORDED }

        terminal.transactionCount(intent) shouldBe 1
        terminal.publications(PaymentSucceeded::class.java, intent) shouldBe 1
        shouldThrow<ConflictException> {
            payments.reportCardResult(intent, terminal.approved(nsu = nsu, amount = "300.00", authorization = "OTHER1"))
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
    }

    @Test
    fun `an approved capture after the authorization validity, with its intent still pending, captures`() {
        val id = support.authorized("500.00")
        clock.ahead(properties.tef.preAuthorizationValidity - Duration.ofMinutes(5)) {
            val intent = support.capture(id, "300.00")
            clock.ahead(Duration.ofMinutes(6)) {
                payments.cardAuthorization(id)?.status shouldBe CardAuthorizationStatus.EXPIRED
                payments.intent(intent)?.status shouldBe PaymentIntentStatus.PENDING

                payments.reportCardResult(intent, terminal.approved(amount = "300.00")) shouldBe
                    CardReportOutcome.RECORDED

                support.statusOf(id) shouldBe "CAPTURED"
                support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
            }
        }
    }

    @Test
    fun `a confirmed capture intent is refundable through the TEF refund`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "300.00")
        payments.refundSupport(intent) shouldBe RefundSupport.NOT_SUPPORTED
        payments.reportCardResult(intent, terminal.approved(amount = "300.00"))

        payments.refundSupport(intent) shouldBe RefundSupport.SUPPORTED
    }

    @Test
    fun `the capture trail and log carry no NSU nor authorization code`() {
        val id = support.authorized("500.00")
        val intent = support.capture(id, "300.00")
        val report = terminal.approved(amount = "300.00", authorization = "SECRETAUTH")
        payments.reportCardResult(intent, report)

        val trail = cardTrail().joinToString("\n")
        trail shouldNotContain checkNotNull(report.nsu)
        trail shouldNotContain "SECRETAUTH"
    }

    /** A trilha das ações de cartão (o início da captura, o reporte e a pré-autorização), com os retratos. */
    private fun cardTrail(): List<String> =
        jdbc
            .sql(
                "SELECT concat(action, ' ', CAST(before_state AS text), ' ', CAST(after_state AS text)) " +
                    "FROM audit.audit_entry WHERE action LIKE 'payments.card%'",
            ).query(String::class.java)
            .list()
            .filterNotNull()

    private fun discrepancies(intent: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :intent AND kind = 'CARD_APPROVED_AFTER_FINAL'",
            ).param("intent", intent.value)
            .query(Int::class.java)
            .single()
}
