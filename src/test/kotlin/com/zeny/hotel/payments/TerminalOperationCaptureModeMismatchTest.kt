package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration

/**
 * A order de pré-autorização achada pela verificação de uma venda (D3 e Review Focus 1 da E23 do M7): a order com
 * `capture_mode: manual`, pendente ou `AUTHORIZED` (`action_required`/`waiting_capture` com o pagamento), nunca casa
 * com a intenção: segura-a como `MISMATCH`, sem pagamento, sem confirmação e sem evento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalOperationCaptureModeMismatchTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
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

    private fun manual(body: String) =
        body.replace("\"type\":\"point\",", "\"type\":\"point\",\"capture_mode\":\"manual\",")

    /** A order `AUTHORIZED` do `FAKE_PSP`: `action_required`/`waiting_capture`, captura manual e o pagamento. */
    private fun authorized(sent: TerminalCheckTestSupport.Sent): String {
        val waiting =
            payment(
                status = "action_required",
            ).replace("\"status\":", "\"status_detail\":\"waiting_capture\",\"status\":")
        return manual(order(sent.orderId, sent.reference, "action_required", waiting))
            .replace("\"type\":\"point\",", "\"type\":\"point\",\"status_detail\":\"waiting_capture\",")
    }

    @Test
    fun `a manual or authorized order found by a sale check holds the intent without payment`() {
        val orders =
            mapOf(
                "manual pendente" to { sent: TerminalCheckTestSupport.Sent ->
                    manual(order(sent.orderId, sent.reference, "at_terminal"))
                },
                "manual aprovada" to { sent: TerminalCheckTestSupport.Sent ->
                    manual(order(sent.orderId, sent.reference, "processed", payment()))
                },
                "autorizada" to { sent: TerminalCheckTestSupport.Sent -> authorized(sent) },
            )
        orders.forEach { (name, body) ->
            withClue(name) {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                support.stubOrder(sent.orderId, body(sent))

                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(sent.intentId).shouldBeEmpty()
                support.publications(sent.intentId) shouldBe 0
                support.row(sent.intentId).heldReason shouldBe "MISMATCH"
                support.row(sent.intentId).lastState shouldBe null
                payments.terminalOperation(sent.intentId)?.held shouldBe true
                clock.advance(Duration.ofMinutes(10))
                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.NotApplicable
                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
            }
        }
    }
}
