package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.ProviderFailure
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
 * A resposta que não casa ou desconhecida (Review Focus 1 da E18 do M7). A order de outra referência, de outro terminal
 * ou de outro valor (na order ou no pagamento) não confirma nem grava nada: a intenção fica segura (`MISMATCH`, visível
 * na leitura), sai da verificação automática e não vence. A situação desconhecida, o aprovado sem pagamento e o id com
 * cara de número de cartão não gravam nada: a intenção segue consultada na cadência máxima, sem vencer, e só fica
 * segura (`UNKNOWN_STATE`) depois da validade mais a janela do aviso tardio; uma situação desconhecida seguida de
 * `processed` confirma.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalOperationMismatchTest(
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

    @Test
    fun `an answer that does not match holds the intent, records nothing and leaves the automatic checks`() {
        val mismatches =
            mapOf(
                "outra referência" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, "z".repeat(REFERENCE_LENGTH), "processed", payment())
                },
                "outro terminal" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "processed", payment(), terminal = "OTHER_TERMINAL")
                },
                "outro valor na order" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "processed", payment(), amount = "51.00")
                },
                "outro valor no pagamento" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "processed", payment(amount = "49.00"))
                },
                "outro valor numa order pendente" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "at_terminal", amount = "51.00")
                },
            )
        mismatches.forEach { (name, body) ->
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

                // Fora da verificação automática: nem o job a escolhe nem a verificação a consulta ou vence.
                support.parkOthers(sent.intentId)
                support.dueNow(sent.intentId)
                checks.checkDue().checked shouldBe 0
                clock.advance(Duration.ofMinutes(10))
                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.NotApplicable
                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.queries(sent.orderId) shouldBe 1
            }
        }
    }

    @Test
    fun `an unknown state records nothing, keeps being queried at the longest cadence without expiring`() {
        val unknowns =
            mapOf(
                "action_required" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "action_required")
                },
                "refunded" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "refunded", payment())
                },
                "texto qualquer" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "whatever")
                },
                "aprovada sem pagamento" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "processed")
                },
                "pagamento com cara de PAN" to { sent: TerminalCheckTestSupport.Sent ->
                    order(sent.orderId, sent.reference, "processed", payment(id = TerminalCheckTestSupport.TEST_PAN))
                },
            )
        unknowns.forEach { (name, body) ->
            withClue(name) {
                val sent = support.sent(expiresIn = Duration.ofMinutes(1))
                support.stubOrder(sent.orderId, body(sent))
                clock.advance(Duration.ofMinutes(5))

                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
                support.cardTransactions(sent.intentId).shouldBeEmpty()
                val row = support.row(sent.intentId)
                row.lastState shouldBe null
                row.heldReason shouldBe null
                row.nextCheckAt shouldBe support.now() + Duration.ofMinutes(30)
                payments.terminalOperation(sent.intentId)?.held shouldBe false
            }
        }
    }

    @Test
    fun `an unknown state followed by processed confirms the intent`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "action_required"))
        clock.advance(Duration.ofMinutes(5))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        clock.advance(Duration.ofMinutes(30))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed

        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.cardTransactions(sent.intentId).single().outcome shouldBe CardReportOutcome.RECORDED
        support.publications(sent.intentId) shouldBe 1
    }

    @Test
    fun `an unknown state is held only after the validity plus the late notice window`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "action_required"))
        clock.advance(Duration.ofHours(23))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.intentId).heldReason shouldBe null

        clock.advance(Duration.ofHours(1).plusMinutes(2))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)

        support.row(sent.intentId).heldReason shouldBe "UNKNOWN_STATE"
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        payments.terminalOperation(sent.intentId)?.held shouldBe true
    }

    private companion object {
        const val REFERENCE_LENGTH = 32
    }
}
