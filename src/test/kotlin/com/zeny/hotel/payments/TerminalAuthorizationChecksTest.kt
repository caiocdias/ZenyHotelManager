package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalAuthorizationStore
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * A verificação pela consulta da pré-autorização Smart POS (D6, D7 e D10 e Review Focus 1 e 2 da E23 do M7), contra o
 * `FAKE_PSP` no WireMock: a order `AUTHORIZED` aprova com a validade contada da aprovação limitada a
 * `[criação, agora]`, a recusada ou cancelada recusa, nos dois a verificação para; a pendente anda a cadência; a order
 * que não casa (inclusive a venda) segura como `MISMATCH`; a resposta que não se entende só segura no fim da janela; o
 * pedido de início esgotado com a order achada segura como `ORDER_NOT_RECORDED`; nenhum dado de cartão além do que o
 * banco aceita chega ao banco, ao log nem à trilha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.tef.enabled=false",
        ],
)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalAuthorizationChecksTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val terminals: TerminalAuthorizationStore,
    @Autowired private val transactionManager: PlatformTransactionManager,
) : FakePspIntegrationTest() {
    private val support = TerminalAuthorizationTestSupport(payments, jdbc)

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

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun iso(instant: Instant) = instant.toString()

    @Test
    fun `an AUTHORIZED order authorizes with the validity counted from the approval and the checks stop`() {
        val created = now()
        val sent = support.sent()
        clock.advance(Duration.ofMinutes(10))
        val approvedAt = created.plus(Duration.ofMinutes(5))
        val paymentId = newPaymentId()
        support.stubOrder(
            sent.orderId,
            authorizedOrder(
                sent.reference,
                sent.orderId,
                payment = authorizedPayment(paymentId, approvedAt = iso(approvedAt)),
            ),
        )

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Confirmed

        val approval = support.approval(sent.id)
        approval.status shouldBe "AUTHORIZED"
        approval.validUntil shouldBe approvedAt.plus(Duration.ofDays(7))
        approval.terminalId shouldBe TerminalOperationTestSupport.ALIAS
        approval.providerPaymentId shouldBe paymentId
        approval.authorizationCode shouldBe "A1B2C3"
        approval.last4 shouldBe "4321"
        approval.brand.shouldNotBeNull()
        approval.nsu shouldBe null
        support.row(sent.id).lastState shouldBe "AUTHORIZED"

        // A verificação para na aprovada: nenhuma consulta nova.
        val queries = support.queries(sent.orderId)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable
        support.queries(sent.orderId) shouldBe queries
        support.providerReports(sent.id) shouldBe 0
    }

    @Test
    fun `the approval instant is capped to the creation and to now`() {
        val created = now()
        val before = support.sent()
        val after = support.sent()
        clock.advance(Duration.ofMinutes(10))
        val cappedNow = now()
        support.stubOrder(
            before.orderId,
            authorizedOrder(
                before.reference,
                before.orderId,
                payment = authorizedPayment(approvedAt = iso(created.minus(Duration.ofDays(2)))),
            ),
        )
        support.stubOrder(
            after.orderId,
            authorizedOrder(
                after.reference,
                after.orderId,
                payment = authorizedPayment(approvedAt = iso(cappedNow.plus(Duration.ofDays(2)))),
            ),
        )

        checks.check(before.id) shouldBe TerminalCheckOutcome.Confirmed
        checks.check(after.id) shouldBe TerminalCheckOutcome.Confirmed

        support.approval(before.id).validUntil shouldBe created.plus(Duration.ofDays(7))
        support.approval(after.id).validUntil shouldBe cappedNow.plus(Duration.ofDays(7))
    }

    @Test
    fun `a failed or canceled order declines the authorization and the checks stop`() {
        mapOf("failed" to "failed", "canceled" to "canceled", "expired" to "expired").forEach { (name, status) ->
            withClue(name) {
                val sent = support.sent()
                support.stubOrder(sent.orderId, order(sent.reference, status, sent.orderId))

                checks.check(sent.id) shouldBe TerminalCheckOutcome.Failed

                support.approval(sent.id).status shouldBe "DECLINED"
                support.row(sent.id).lastFinal shouldBe true
                val queries = support.queries(sent.orderId)
                checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable
                support.queries(sent.orderId) shouldBe queries
            }
        }
    }

    @Test
    fun `a pending order keeps the authorization pending and moves the cadence`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(60))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.StillPending

        support.approval(sent.id).status shouldBe "PENDING"
        val first = support.row(sent.id)
        first.checks shouldBe 1
        first.lastState shouldBe "PENDING"
        first.lastFinal shouldBe false
        first.nextCheckAt shouldBe now() + Duration.ofSeconds(30)

        // Com 20 minutos de idade, o próximo intervalo é um décimo dela (2 minutos), e o teto é de 30 minutos.
        clock.advance(Duration.ofMinutes(20))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.StillPending
        support.row(sent.id).nextCheckAt shouldBe now() + Duration.ofMinutes(2)
    }

    @Test
    fun `an order that does not match holds the authorization as MISMATCH and a sale order never confirms it`() {
        val orders =
            mapOf<String, (TerminalAuthorizationTestSupport.Sent) -> String>(
                "another reference" to { s -> authorizedOrder("z".repeat(REFERENCE_LENGTH), s.orderId) },
                "another terminal" to { s -> authorizedOrder(s.reference, s.orderId, terminal = "OTHER_TERMINAL") },
                "another amount" to { s -> authorizedOrder(s.reference, s.orderId, amount = "51.00") },
                "another payment amount" to { s ->
                    authorizedOrder(s.reference, s.orderId, payment = authorizedPayment(amount = "49.00"))
                },
                "a pending sale" to { s -> order(s.reference, "created", s.orderId, capture = null) },
                "an approved sale" to { s ->
                    TerminalCheckTestSupport.order(
                        s.orderId,
                        s.reference,
                        "processed",
                        TerminalCheckTestSupport.payment(),
                    )
                },
                "a captured manual order" to { s ->
                    TerminalCheckTestSupport
                        .order(s.orderId, s.reference, "processed", TerminalCheckTestSupport.payment())
                        .replace("\"type\":\"point\",", "\"type\":\"point\",\"capture_mode\":\"manual\",")
                },
            )
        orders.forEach { (name, body) ->
            withClue(name) {
                val sent = support.sent()
                support.stubOrder(sent.orderId, body(sent))

                checks.check(sent.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

                support.approval(sent.id).status shouldBe "PENDING"
                support.approval(sent.id).providerPaymentId shouldBe null
                support.row(sent.id).heldReason shouldBe "MISMATCH"
                support.row(sent.id).lastState shouldBe null
                payments.cardAuthorizationTerminal(sent.id)?.held shouldBe true
                clock.advance(Duration.ofMinutes(10))
                checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable
                support.approval(sent.id).status shouldBe "PENDING"
            }
        }
    }

    @Test
    fun `saleOrderHolds an approved sale order found by the check never confirms the authorization`() {
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            TerminalCheckTestSupport.order(
                sent.orderId,
                sent.reference,
                "processed",
                TerminalCheckTestSupport.payment(),
            ),
        )

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)

        support.approval(sent.id).status shouldBe "PENDING"
        support.approval(sent.id).providerPaymentId shouldBe null
    }

    @Test
    fun `an unknown state only holds at the end of the window`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        // `action_required` sem `waiting_capture` não se entende: a consulta devolve UNKNOWN_OUTCOME.
        support.stubOrder(
            sent.orderId,
            order(sent.reference, "action_required", sent.orderId),
        )

        clock.advance(Duration.ofMinutes(3))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
        support.row(sent.id).heldReason shouldBe null
        support.row(sent.id).nextCheckAt shouldBe now() + Duration.ofMinutes(30)
        support.approval(sent.id).status shouldBe "PENDING"

        clock.advance(Duration.ofDays(1))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.UNKNOWN_STATE)
        support.row(sent.id).heldReason shouldBe "UNKNOWN_STATE"
        support.approval(sent.id).status shouldBe "PENDING"
    }

    @Test
    fun `an exhausted start request with the order found by the search holds as ORDER_NOT_RECORDED`() {
        listOf("FAILED", "DISMISSED").forEach { status ->
            withClue(status) {
                val id = support.start(expiresIn = Duration.ofMinutes(1))
                val reference = support.reference(id)
                uncertainSend(id, reference)
                // O pedido esgotado: `FAILED` (as tentativas se esgotaram) e, depois, `DISMISSED`.
                listOf("FAILED", "DISMISSED").take(if (status == "FAILED") 1 else 2).forEach { step ->
                    jdbc
                        .sql(
                            "UPDATE payments.provider_request SET status = :status, last_failure = 'UNKNOWN_OUTCOME' " +
                                "WHERE id = :id",
                        ).param("status", step)
                        .param("id", support.requestId(id))
                        .update()
                }
                TerminalOperationTestSupport.stubSearch(reference, order(reference))
                clock.advance(Duration.ofMinutes(4))

                checks.check(id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.ORDER_NOT_RECORDED)

                support.row(id).heldReason shouldBe "ORDER_NOT_RECORDED"
                support.approval(id).status shouldBe "PENDING"
            }
        }
    }

    @Test
    fun `cardDataNeverStored the response card data reaches only the accepted columns, the log and the trail never`(
        output: CapturedOutput,
    ) {
        val sent = support.sent()
        val paymentId = newPaymentId()
        support.stubOrder(
            sent.orderId,
            authorizedOrder(sent.reference, sent.orderId, payment = authorizedPayment(paymentId)),
        )

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Confirmed

        val approval = support.approval(sent.id)
        // O PAN de first_digits nunca é lido: nenhuma tabela do módulo o guarda.
        listOf(
            "payments.card_authorization",
            "payments.terminal_authorization",
            "payments.card_authorization_report",
            "payments.provider_request",
            "audit.audit_entry",
        ).forEach { table -> support.rowsWithTestPan(table) shouldBe 0 }
        // O que o banco aceita da resposta: a bandeira, os 4 últimos, a autorização e o id do pagamento.
        approval.last4 shouldBe "4321"
        approval.authorizationCode shouldBe "A1B2C3"
        approval.providerPaymentId shouldBe paymentId
        val trail = support.trailText(sent.id)
        trail.shouldNotContain("A1B2C3")
        trail.shouldNotContain("4321")
        trail.shouldNotContain(paymentId)
        approval.brand?.let { trail.shouldNotContain(it) }
        listOf(TerminalCheckTestSupport.TEST_PAN, "A1B2C3", paymentId, "4321").forEach { secret ->
            output.all.shouldNotContain(secret)
        }
    }

    @Test
    fun `a payment id that looks like a card number is not an approval`() {
        val sent = support.sent()
        support.stubOrder(
            sent.orderId,
            authorizedOrder(
                sent.reference,
                sent.orderId,
                payment = authorizedPayment(TerminalCheckTestSupport.TEST_PAN),
            ),
        )

        checks.check(sent.id) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)

        support.approval(sent.id).status shouldBe "PENDING"
        support.approval(sent.id).providerPaymentId shouldBe null
        listOf("payments.card_authorization", "payments.terminal_authorization", "audit.audit_entry").forEach {
            support.rowsWithTestPan(it) shouldBe 0
        }
    }

    @Test
    fun `a transport failure only moves the cadence`() {
        val sent = support.sent()
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${sent.orderId}")).willReturn(aResponse().withStatus(503)),
        )

        checks.check(sent.id) shouldBe TerminalCheckOutcome.QueryFailed(ProviderFailure.SERVER_ERROR)

        support.approval(sent.id).status shouldBe "PENDING"
        val row = support.row(sent.id)
        row.checks shouldBe 1
        row.lastState shouldBe null
        row.nextCheckAt shouldBe now() + Duration.ofSeconds(30)
    }

    @Test
    fun `the hold for an order not recorded only writes while the start request is exhausted when written`() {
        val id = support.start(expiresIn = Duration.ofMinutes(1))
        uncertainSend(id, support.reference(id))
        val requestId = support.requestId(id)
        val writes = TransactionTemplate(transactionManager)
        // O pedido marcado ainda pendente: um `retry` do operador entre a releitura e a escrita o deixa assim.
        writes.execute {
            terminals.hold(id, TerminalHoldReason.ORDER_NOT_RECORDED, exhaustedRequest = requestId)
        } shouldBe false
        support.row(id).heldReason shouldBe null

        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME' " +
                    "WHERE id = :id",
            ).param("id", requestId)
            .update() shouldBe 1

        writes.execute {
            terminals.hold(id, TerminalHoldReason.ORDER_NOT_RECORDED, exhaustedRequest = requestId)
        } shouldBe true
        support.row(id).heldReason shouldBe "ORDER_NOT_RECORDED"
    }

    /** A criação que passa do prazo de leitura: resultado incerto, a marca fica e a tentativa conta. */
    private fun uncertainSend(
        id: CardAuthorizationId,
        reference: String,
    ) {
        val before = FakePspServed.count("POST", ORDERS)
        TerminalOperationTestSupport.stubCreate(reference, order(reference), delayMs = PAST_READ_TIMEOUT_DELAY_MS)
        sender.send(support.requestId(id)) shouldBe
            RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", now() + Duration.ofMinutes(1))
        FakePspServed.await("POST", ORDERS, before + 1)
        requestStore.find(support.requestId(id))?.inFlight shouldBe true
    }

    private companion object {
        const val REFERENCE_LENGTH = 32
    }
}
