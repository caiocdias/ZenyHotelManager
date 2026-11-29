package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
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
 * A liberação da pré-autorização TEF reportada pelo terminal (E19 do M7): aprovada numa `AUTHORIZED` sem captura
 * pendente (também a vencida pela validade) a deixa `RELEASED`; aprovada com captura pendente ou fora de `AUTHORIZED`
 * fica gravada como `DISCREPANCY` sem mudar nada (o terminal já liberou, nunca `409`); recusada fica gravada;
 * idempotente pelo terminal, o NSU e `RELEASE`.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardAuthorizationReleaseTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired private val properties: PaymentsProperties,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `an approved release of an AUTHORIZED authorization releases all of it`() {
        val id = support.authorized("500.00")

        payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00")) shouldBe
            CardReportOutcome.RECORDED

        val view = payments.cardAuthorization(id).shouldNotBeNull()
        view.status shouldBe CardAuthorizationStatus.RELEASED
        view.releasedAmount shouldBe view.amount
        view.capturedAmount.isPositive() shouldBe false
        support.capturedAndReleased(id) shouldBe ("0.00" to "500.00")
        support.releaseOutcomes(id) shouldBe listOf("RECORDED")
    }

    @Test
    fun `an authorization past its validity is still released`() {
        val id = support.authorized("500.00")
        // O contexto e o banco são compartilhados: o relógio volta no fim, para nada ficar à frente da hora real.
        val start = clock.instant()
        try {
            clock.advance(properties.tef.preAuthorizationValidity + Duration.ofMinutes(1))
            payments.cardAuthorization(id)?.status shouldBe CardAuthorizationStatus.EXPIRED

            payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00")) shouldBe
                CardReportOutcome.RECORDED

            payments.cardAuthorization(id)?.status shouldBe CardAuthorizationStatus.RELEASED
            support.capturedAndReleased(id) shouldBe ("0.00" to "500.00")
        } finally {
            clock.advance(Duration.between(clock.instant(), start))
        }
    }

    @Test
    fun `a release amount other than the authorized one without a recorded pair is CARD_AMOUNT_MISMATCH`() {
        val id = support.authorized("500.00")

        shouldThrow<BusinessRuleException> {
            payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "200.00"))
        }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH

        support.statusOf(id) shouldBe "AUTHORIZED"
        support.releaseOutcomes(id) shouldBe emptyList()
    }

    @Test
    fun `the release is idempotent by terminal, NSU and RELEASE and any difference is CARD_REPORT_CONFLICT`() {
        val id = support.authorized("500.00")
        val other = support.authorized("500.00")
        val report = terminal.approved(amount = "500.00")
        payments.reportCardAuthorizationRelease(id, report)
        val trail = support.trail().size

        repeat(2) { payments.reportCardAuthorizationRelease(id, report) shouldBe CardReportOutcome.RECORDED }

        support.releaseOutcomes(id) shouldBe listOf("RECORDED")
        support.trail().size shouldBe trail
        shouldThrow<ConflictException> {
            payments.reportCardAuthorizationRelease(
                id,
                terminal.approved(nsu = checkNotNull(report.nsu), amount = "500.00", authorization = "OTHER1"),
            )
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        shouldThrow<ConflictException> { payments.reportCardAuthorizationRelease(other, report) }.code shouldBe
            PaymentsErrorCodes.CARD_REPORT_CONFLICT
        // O par gravado vem antes do valor: o replay com outro valor é conflito, nunca CARD_AMOUNT_MISMATCH.
        shouldThrow<ConflictException> {
            payments.reportCardAuthorizationRelease(
                id,
                terminal.approved(nsu = checkNotNull(report.nsu), amount = "1.00"),
            )
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        support.statusOf(other) shouldBe "AUTHORIZED"
        support.releaseOutcomes(other) shouldBe emptyList()
    }

    @Test
    fun `the release pair is apart from the pre-authorization pair`() {
        val id = support.start("500.00")
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(id, terminal.approved(nsu = nsu, amount = "500.00"))

        payments.reportCardAuthorizationRelease(id, terminal.approved(nsu = nsu, amount = "500.00")) shouldBe
            CardReportOutcome.RECORDED

        support.statusOf(id) shouldBe "RELEASED"
    }

    @Test
    fun `an approved release with a pending capture is a DISCREPANCY and the capture still goes through`() {
        val id = support.authorized("500.00")
        val capture = support.capture(id, "300.00")

        payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00")) shouldBe
            CardReportOutcome.DISCREPANCY

        support.statusOf(id) shouldBe "AUTHORIZED"
        support.releaseOutcomes(id) shouldBe listOf("DISCREPANCY")
        payments.reportCardResult(capture, terminal.approved(amount = "300.00")) shouldBe CardReportOutcome.RECORDED
        support.statusOf(id) shouldBe "CAPTURED"
        support.capturedAndReleased(id) shouldBe ("300.00" to "200.00")
    }

    @Test
    fun `an approved release outside AUTHORIZED is a DISCREPANCY and changes nothing`() {
        val pending = support.start("500.00")
        val declined = support.start("500.00")
        payments.reportCardAuthorizationResult(declined, terminal.declined(amount = "500.00"))
        val captured = support.authorized("500.00")
        payments.reportCardResult(support.capture(captured, "500.00"), terminal.approved(amount = "500.00"))
        val released = support.authorized("500.00")
        payments.reportCardAuthorizationRelease(released, terminal.approved(amount = "500.00"))

        mapOf(
            pending to "PENDING",
            declined to "DECLINED",
            captured to "CAPTURED",
            released to "RELEASED",
        ).forEach { (id, status) ->
            val before = support.capturedAndReleased(id)
            payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00")) shouldBe
                CardReportOutcome.DISCREPANCY
            support.statusOf(id) shouldBe status
            support.capturedAndReleased(id) shouldBe before
            support.releaseOutcomes(id).last() shouldBe "DISCREPANCY"
        }
    }

    @Test
    fun `a declined release is recorded and changes nothing`() {
        val id = support.authorized("500.00")

        payments.reportCardAuthorizationRelease(
            id,
            terminal.declined(nsu = terminal.newNsu(), amount = "500.00"),
        ) shouldBe
            CardReportOutcome.DECLINED

        support.statusOf(id) shouldBe "AUTHORIZED"
        support.releaseOutcomes(id) shouldBe listOf("DECLINED")
        support.capture(id, "100.00")
    }

    @Test
    fun `a released authorization cannot be captured`() {
        val id = support.authorized("500.00")
        payments.reportCardAuthorizationRelease(id, terminal.approved(amount = "500.00"))

        shouldThrow<ConflictException> { support.capture(id, "100.00") }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE
    }

    @Test
    fun `an unknown authorization is a programming error`() {
        shouldThrow<IllegalArgumentException> {
            payments.reportCardAuthorizationRelease(CardAuthorizationId.new(), terminal.approved())
        }
    }

    @Test
    fun `the release trail carries no NSU nor authorization code`() {
        val id = support.authorized("500.00")
        val report = terminal.approved(amount = "500.00", authorization = "SECRETAUTH")
        payments.reportCardAuthorizationRelease(id, report)

        val trail = support.trail().joinToString("\n")
        trail shouldNotContain checkNotNull(report.nsu)
        trail shouldNotContain "SECRETAUTH"
    }
}
