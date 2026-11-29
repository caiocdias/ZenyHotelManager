package com.zeny.hotel.payments

import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O reporte do terminal para a pré-autorização TEF (E19 do M7), em duas fases: aprovado (`AUTHORIZED`, sem
 * `PaymentSucceeded` nem intenção), recusado, repetido, conflitante, de valor diferente, tardio (`DISCREPANCY`) e com
 * PAN. O NSU e a autorização nunca vão à trilha nem ao log.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
class CardAuthorizationReportTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)
    private val terminal = support.reports

    @Test
    fun `an approved report authorizes with the terminal data and creates no intent and no PaymentSucceeded`() {
        val id = support.start()
        val report = terminal.approved()

        payments.reportCardAuthorizationResult(id, report) shouldBe CardReportOutcome.RECORDED

        val view = payments.cardAuthorization(id).shouldNotBeNull()
        view.status shouldBe CardAuthorizationStatus.AUTHORIZED
        view.nsu shouldBe report.nsu
        view.authorizationCode shouldBe "AUTH01"
        view.acquirer shouldBe "STONE"
        support.outcomes(id) shouldBe listOf("RECORDED")
        support.intentsAndEvents() shouldBe (0 to 0)
    }

    @Test
    fun `a declined report declines the authorization`() {
        val id = support.start()

        payments.reportCardAuthorizationResult(id, terminal.declined(nsu = terminal.newNsu())) shouldBe
            CardReportOutcome.DECLINED

        support.statusOf(id) shouldBe "DECLINED"
        support.outcomes(id) shouldBe listOf("DECLINED")
    }

    @Test
    fun `a different amount without a recorded pair is CARD_AMOUNT_MISMATCH and nothing is written`() {
        val id = support.start()

        shouldThrow<BusinessRuleException> {
            payments.reportCardAuthorizationResult(id, terminal.approved(amount = "149.99"))
        }.code shouldBe PaymentsErrorCodes.CARD_AMOUNT_MISMATCH

        support.statusOf(id) shouldBe "PENDING"
        support.reportRows(id) shouldBe 0
    }

    @Test
    fun `the same report again gives the same result with no new row and no new trail`() {
        val id = support.start()
        val report = terminal.approved()
        payments.reportCardAuthorizationResult(id, report)
        val trail = support.trail().size

        repeat(2) { payments.reportCardAuthorizationResult(id, report) shouldBe CardReportOutcome.RECORDED }

        support.reportRows(id) shouldBe 1
        support.trail() shouldHaveSize trail
        val declined = support.start()
        val refusal = terminal.declined(nsu = terminal.newNsu())
        payments.reportCardAuthorizationResult(declined, refusal)
        payments.reportCardAuthorizationResult(declined, refusal) shouldBe CardReportOutcome.DECLINED
        support.reportRows(declined) shouldBe 1
    }

    @Test
    fun `the pair recorded with other data or for another authorization is CARD_REPORT_CONFLICT`() {
        val first = support.start()
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(first, terminal.approved(nsu = nsu))
        val second = support.start()

        shouldThrow<ConflictException> {
            payments.reportCardAuthorizationResult(first, terminal.approved(nsu = nsu, authorization = "OTHER1"))
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT
        shouldThrow<ConflictException> {
            payments.reportCardAuthorizationResult(second, terminal.approved(nsu = nsu))
        }.code shouldBe PaymentsErrorCodes.CARD_REPORT_CONFLICT

        support.statusOf(second) shouldBe "PENDING"
        support.reportRows(second) shouldBe 0
        support.reportRows(first) shouldBe 1
    }

    @Test
    fun `an approved report on a final or already approved authorization is a DISCREPANCY and changes nothing`() {
        val declined = support.start()
        payments.reportCardAuthorizationResult(declined, terminal.declined())
        val approved = support.start()
        payments.reportCardAuthorizationResult(approved, terminal.approved())

        payments.reportCardAuthorizationResult(declined, terminal.approved()) shouldBe CardReportOutcome.DISCREPANCY
        payments.reportCardAuthorizationResult(approved, terminal.approved()) shouldBe CardReportOutcome.DISCREPANCY

        support.statusOf(declined) shouldBe "DECLINED"
        support.statusOf(approved) shouldBe "AUTHORIZED"
        support.outcomes(declined) shouldBe listOf("DECLINED", "DISCREPANCY")
        support.outcomes(approved) shouldBe listOf("RECORDED", "DISCREPANCY")
    }

    @Test
    fun `a declined report on an already approved authorization is DECLINED and writes nothing`() {
        val id = support.start()
        payments.reportCardAuthorizationResult(id, terminal.approved())
        val trail = support.trail().size

        payments.reportCardAuthorizationResult(id, terminal.declined(nsu = terminal.newNsu())) shouldBe
            CardReportOutcome.DECLINED

        support.reportRows(id) shouldBe 1
        support.trail() shouldHaveSize trail
    }

    @Test
    fun `a card number in any field is refused and nothing is written or logged`(output: CapturedOutput) {
        val id = support.start()
        val pan = "4111111111111111"

        shouldThrow<InvalidInputException> { terminal.approved(nsu = pan) }.code shouldBe
            ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
        shouldThrow<InvalidInputException> { terminal.approved(authorization = pan) }.code shouldBe
            ErrorCodes.CARD_NUMBER_NOT_ACCEPTED

        support.reportRows(id) shouldBe 0
        output.all shouldNotContain pan
    }

    @Test
    fun `the trail of each write has no NSU and no authorization code`() {
        val id = support.start()
        val nsu = terminal.newNsu()
        payments.reportCardAuthorizationResult(id, terminal.approved(nsu = nsu, authorization = "ZZAUTH9"))

        val trail = support.trail()

        trail.isNotEmpty() shouldBe true
        trail.forEach {
            it shouldNotContain nsu
            it shouldNotContain "ZZAUTH9"
        }
        trail.any { it.contains("payments.card-authorization.report") } shouldBe true
    }

    @Test
    fun `two simultaneous reports of the same pair on two authorizations give one RECORDED and one conflict`() {
        repeat(ROUNDS) {
            val first = support.start()
            val second = support.start()
            val nsu = terminal.newNsu()
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results =
                    listOf(first, second)
                        .map { id ->
                            pool.submit(
                                Callable {
                                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    runCatching {
                                        payments.reportCardAuthorizationResult(
                                            id,
                                            terminal.approved(nsu = nsu),
                                        )
                                    }
                                },
                            )
                        }.map { future -> future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                results.mapNotNull { result -> result.getOrNull() } shouldBe listOf(CardReportOutcome.RECORDED)
                results
                    .mapNotNull { result ->
                        result.exceptionOrNull()
                    }.single()
                    .shouldBeInstanceOf<ConflictException>()
                support.reportRows(first) + support.reportRows(second) shouldBe 1
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
