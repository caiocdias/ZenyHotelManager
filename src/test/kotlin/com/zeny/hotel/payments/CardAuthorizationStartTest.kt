package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * O início e a leitura da pré-autorização TEF (E19 do M7): `PENDING` com a janela do reporte de agora mais a pedida (ou
 * `zeny.payments.tef.intent-validity`), as recusas sem nada gravado, e a leitura que dá `EXPIRED` à `AUTHORIZED` de
 * validade passada, sem escrita.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
class CardAuthorizationStartTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
) {
    private val support = CardAuthorizationTestSupport(payments, jdbc)

    @Test
    fun `starting records a PENDING authorization with the default report window and no other state`() {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)

        val view = payments.startCardAuthorization(request())

        view.status shouldBe CardAuthorizationStatus.PENDING
        view.mode shouldBe CardMode.TEF
        view.amount shouldBe Money.of(AMOUNT)
        view.reportExpiresAt shouldBe now.plus(Duration.ofMinutes(15))
        view.validUntil.shouldBeNull()
        view.nsu.shouldBeNull()
        view.capturedAmount shouldBe Money.ZERO
        view.releasedAmount shouldBe Money.ZERO
        view.captureIntentId.shouldBeNull()
        payments.cardAuthorization(view.id) shouldBe view
        support.intentsAndEvents() shouldBe (0 to 0)
    }

    @Test
    fun `the report window is the one asked for, from 1 to 60 minutes`() {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        listOf(1L, 60L).forEach { minutes ->
            payments.startCardAuthorization(request(expiresIn = Duration.ofMinutes(minutes))).reportExpiresAt shouldBe
                now.plus(Duration.ofMinutes(minutes))
        }
    }

    @Test
    fun `an amount outside 0,01 to 1000000,00 or a window outside 1 to 60 minutes is a 400 and nothing is written`() {
        val before = support.authorizationRows()
        listOf(
            request(amount = "0.00"),
            request(amount = "1000000.01"),
            request(expiresIn = Duration.ofSeconds(59)),
            request(expiresIn = Duration.ofMinutes(61)),
        ).forEach { invalid ->
            shouldThrow<InvalidInputException> { payments.startCardAuthorization(invalid) }.code shouldBe
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        }
        listOf("0.01", "1000000.00").forEach { payments.startCardAuthorization(request(amount = it)) }

        support.authorizationRows() shouldBe before + 2
    }

    @Test
    fun `the Smart POS mode is refused with CARD_AUTHORIZATION_MODE_NOT_SUPPORTED and nothing is written`() {
        val before = support.authorizationRows()

        shouldThrow<BusinessRuleException> {
            payments.startCardAuthorization(request(mode = CardMode.SMART_POS))
        }.code shouldBe PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED

        support.authorizationRows() shouldBe before
    }

    @Test
    fun `an approved authorization is valid for 7 days and reads EXPIRED after that, without writing`() {
        val id = support.start()
        val report = support.reports.approved()
        payments.reportCardAuthorizationResult(id, report) shouldBe CardReportOutcome.RECORDED
        val approvedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)

        val approved = payments.cardAuthorization(id).shouldNotBeNull()
        approved.status shouldBe CardAuthorizationStatus.AUTHORIZED
        approved.validUntil shouldBe approvedAt.plus(Duration.ofDays(7))
        approved.nsu shouldBe report.nsu
        approved.authorizationCode shouldBe report.authorizationCode
        approved.brand shouldBe "VISA"
        approved.last4 shouldBe "1234"
        approved.terminalId shouldBe "T-01"
        approved.toString() shouldNotContain report.nsu!!
        approved.toString() shouldNotContain "AUTH01"

        // O contexto e o banco são compartilhados: o relógio volta no fim, para nada ficar à frente da hora real.
        val start = clock.instant()
        try {
            clock.advance(Duration.ofDays(7))

            payments.cardAuthorization(id).shouldNotBeNull().status shouldBe CardAuthorizationStatus.EXPIRED
            support.statusOf(id) shouldBe "AUTHORIZED"
        } finally {
            clock.advance(Duration.between(clock.instant(), start))
        }
    }

    @Test
    fun `an unknown authorization reads null`() {
        payments.cardAuthorization(CardAuthorizationId.new()).shouldBeNull()
    }

    private fun request(
        amount: String = AMOUNT,
        mode: CardMode = CardMode.TEF,
        expiresIn: Duration? = null,
    ) = CardAuthorizationRequest(
        PaymentPurpose("test.deposit"),
        PaymentTarget("test.target", UuidV7.generate()),
        Money.of(amount),
        mode,
        expiresIn,
    )
}
