package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.CardAuthorizationStore
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * A expiração da pré-autorização TEF pelo job `payments-tef-expiry` (E19 do M7): a `PENDING` de janela do reporte
 * vencida expira; a aprovada entre a seleção e a expiração não vence; o aprovado que chega depois do vencimento fica
 * `DISCREPANCY` e a pré-autorização continua `EXPIRED`.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardAuthorizationExpiryTest(
    @Autowired private val job: TefExpiryJob,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired private val store: CardAuthorizationStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired jdbc: JdbcClient,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)

    @Test
    fun `a PENDING authorization past its report window expires, one inside it stays PENDING`() {
        val overdue = support.start(expiresIn = Duration.ofMinutes(1))
        val alive = support.start(expiresIn = Duration.ofMinutes(30))
        clock.ahead(Duration.ofMinutes(2)) {
            job.run()

            support.statusOf(overdue) shouldBe "EXPIRED"
            support.statusOf(alive) shouldBe "PENDING"
            payments.cardAuthorization(overdue)?.status shouldBe CardAuthorizationStatus.EXPIRED
            job.run()
            support.statusOf(overdue) shouldBe "EXPIRED"
        }
    }

    @Test
    fun `an approved or declined authorization is not expired by the job`() {
        val approved = support.start(expiresIn = Duration.ofMinutes(1))
        payments.reportCardAuthorizationResult(approved, support.reports.approved())
        val declined = support.start(expiresIn = Duration.ofMinutes(1))
        payments.reportCardAuthorizationResult(declined, support.reports.declined())
        clock.ahead(Duration.ofMinutes(2)) {
            job.run()

            support.statusOf(approved) shouldBe "AUTHORIZED"
            support.statusOf(declined) shouldBe "DECLINED"
        }
    }

    @Test
    fun `an authorization approved between the selection and the expiration does not expire`() {
        val id = support.start(expiresIn = Duration.ofMinutes(1))
        clock.ahead(Duration.ofMinutes(2)) {
            val selected = transactions.execute { store.overdue(clock.instant(), SELECTION) }
            selected.contains(id) shouldBe true
            payments.reportCardAuthorizationResult(id, support.reports.approved()) shouldBe CardReportOutcome.RECORDED

            job.run()

            support.statusOf(id) shouldBe "AUTHORIZED"
        }
    }

    @Test
    fun `an approved report after the job expired the authorization is a DISCREPANCY and it stays EXPIRED`() {
        val id = support.start(expiresIn = Duration.ofMinutes(1))
        clock.ahead(Duration.ofMinutes(2)) {
            job.run()

            payments.reportCardAuthorizationResult(id, support.reports.approved()) shouldBe
                CardReportOutcome.DISCREPANCY

            support.statusOf(id) shouldBe "EXPIRED"
            support.outcomes(id) shouldBe listOf("DISCREPANCY")
            payments.cardAuthorization(id)?.validUntil shouldBe null
            // A liberação aprovada de uma pré-autorização que o job venceu de PENDING também é a divergência.
            payments.reportCardAuthorizationRelease(id, support.reports.approved()) shouldBe
                CardReportOutcome.DISCREPANCY
            support.statusOf(id) shouldBe "EXPIRED"
        }
    }

    private companion object {
        const val SELECTION = 1000
    }
}
