package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * O aviso de uma order (`TerminalOperationStore.markRequested`, para o webhook da E22): marca a verificação da intenção
 * do provedor e da order dados, `PENDING` ou `EXPIRED` dentro da janela do aviso tardio, para já; não marca a segura, a
 * de outro provedor, a de outra order nem a vencida há mais que a janela.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalOperationMarkRequestedTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val operations: TerminalOperationStore,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    private val support = TerminalCheckTestSupport(payments, jdbc, clock)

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
    fun `a pending intent of the provider and the order is marked for now`() {
        val sent = support.sent()

        marked(FAKE_PSP, sent.orderId) shouldBe listOf(sent.intentId)

        val row = support.row(sent.intentId)
        row.requestedAt shouldBe support.now()
        row.nextCheckAt shouldBe support.now()
    }

    @Test
    fun `an expired intent is marked only within the late notice window`() {
        val sent = expired()
        clock.advance(Duration.ofHours(23))

        marked(FAKE_PSP, sent.orderId) shouldBe listOf(sent.intentId)

        clock.advance(Duration.ofHours(2))

        marked(FAKE_PSP, sent.orderId).shouldBeEmpty()
    }

    @Test
    fun `a succeeded intent is marked only within the late notice window`() {
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", TerminalCheckTestSupport.payment()),
        )
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
        clock.advance(Duration.ofHours(23))

        marked(FAKE_PSP, sent.orderId) shouldBe listOf(sent.intentId)

        clock.advance(Duration.ofHours(2))

        marked(FAKE_PSP, sent.orderId).shouldBeEmpty()
    }

    @Test
    fun `a held intent, another provider and another order are not marked`() {
        val held = support.sent()
        support.stubOrder(held.orderId, order(held.orderId, held.reference, "at_terminal", amount = "51.00"))
        checks.check(held.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)
        val pending = support.sent()

        marked(FAKE_PSP, held.orderId).shouldBeEmpty()
        marked(PaymentProviderCode("TEST_ACQUIRER"), pending.orderId).shouldBeEmpty()
        marked(FAKE_PSP, TerminalCheckTestSupport.newOrderId()).shouldBeEmpty()
        support.row(pending.intentId).requestedAt shouldBe null
    }

    private fun marked(
        provider: PaymentProviderCode,
        orderId: String,
    ): List<PaymentIntentId> =
        checkNotNull(transactions.execute { operations.markRequested(provider, orderId, support.now()) })

    private fun expired(): TerminalCheckTestSupport.Sent {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
        clock.advance(Duration.ofMinutes(4))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        return sent
    }
}
