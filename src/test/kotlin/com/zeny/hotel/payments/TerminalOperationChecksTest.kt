package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.TerminalCheckOutcome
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
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import java.time.Duration

/**
 * A verificação pela consulta (D5 da E18 do M7) com a order final sem pagamento e com a order ainda no terminal: a
 * recusada ou cancelada falha a intenção com o código estável, sem transação de cartão; a recusa de pagamento dentro de
 * uma order ainda `at_terminal` não decide nada; a falha de transporte só anda a cadência; a intenção não pendente sem
 * order enviada não consulta nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@RecordApplicationEvents
class TerminalOperationChecksTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = TerminalCheckTestSupport(payments, jdbc, clock)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo
    @Autowired
    private lateinit var events: ApplicationEvents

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
    fun `a declined or canceled order fails the intent with a stable code and records no sale`() {
        mapOf(
            "failed" to "SMART_POS_DECLINED",
            "canceled" to "SMART_POS_CANCELED",
            "expired" to "SMART_POS_CANCELED",
        ).forEach { (status, code) ->
            withClue(status) {
                val sent = support.sent()
                support.stubOrder(
                    sent.orderId,
                    order(sent.orderId, sent.reference, status, payment(status = "rejected")),
                )

                checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Failed

                support.intent(sent.intentId).status shouldBe PaymentIntentStatus.FAILED
                support.failureCode(sent.intentId) shouldBe code
                support.cardTransactions(sent.intentId).shouldBeEmpty()
                // Sem consumidor, o outbox não guarda o PaymentFailed: conta o publicado.
                events.stream(PaymentFailed::class.java).filter { it.intentId == sent.intentId.value }.count() shouldBe
                    1L
                support.publications(sent.intentId) shouldBe 0
                support.row(sent.intentId).lastFinal shouldBe true
            }
        }
    }

    @Test
    fun `a rejected payment inside an order still at the terminal keeps the intent pending`() {
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "at_terminal", payment(status = "rejected")),
        )

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.StillPending

        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.cardTransactions(sent.intentId).shouldBeEmpty()
        val row = support.row(sent.intentId)
        row.lastState shouldBe "PENDING"
        row.lastFinal shouldBe false
        row.checks shouldBe 1
        row.nextCheckAt shouldBe support.now() + Duration.ofSeconds(30)
    }

    @Test
    fun `a transport failure only moves the cadence`() {
        val sent = support.sent()
        FakePspTestServer.server.stubFor(
            get(
                urlEqualTo("${TerminalOperationTestSupport.ORDERS}/${sent.orderId}"),
            ).willReturn(aResponse().withStatus(503)),
        )

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.SERVER_ERROR)

        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        val row = support.row(sent.intentId)
        row.lastState shouldBe null
        row.checks shouldBe 1
        row.nextCheckAt shouldBe support.now() + Duration.ofSeconds(30)
    }

    @Test
    fun `an intent not yet sent and not expired is not queried and its cadence moves`() {
        val started = support.started()
        // Não deixa no banco compartilhado um pedido pendente que o envio de outro teste mandaria ao WireMock.
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'CAPABILITY_MISSING' " +
                    "WHERE payment_intent_id = :id",
            ).param("id", started.intentId.value)
            .update()

        checks.check(started.intentId) shouldBe TerminalCheckOutcome.NotApplicable

        FakePspServed.total() shouldBe 0
        support.row(started.intentId).nextCheckAt shouldBe support.now() + Duration.ofSeconds(30)
    }
}
