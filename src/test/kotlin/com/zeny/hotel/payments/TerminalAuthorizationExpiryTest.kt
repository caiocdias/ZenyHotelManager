package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * O vencimento com prova da pré-autorização Smart POS, o cancelamento da order no terminal e a aprovação tardia (D8 e
 * D9 da E23 do M7), contra o `FAKE_PSP` no WireMock e com o relógio controlado: a pendente com a janela e a margem
 * passadas e a consulta sem aprovação vence e grava o pedido `CANCEL_TERMINAL_AUTHORIZATION`, enviado logo depois; o
 * pedido de início nunca enviado vence sem cancelar; a conciliação do cancelamento consulta a order; a aprovação
 * achada depois do vencimento é uma divergência `PROVIDER` só, e a pré-autorização segue `EXPIRED`.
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
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalAuthorizationExpiryTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val requests: PaymentProviderRequestStore,
    @Autowired private val sender: PaymentRequestSender,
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

    /** Enviada, com a order ainda no terminal, e com a janela do pedido e a margem passadas. */
    private fun pendingPastWindow(): TerminalAuthorizationTestSupport.Sent {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        clock.advance(Duration.ofMinutes(4))
        return sent
    }

    @Test
    fun `a pending order past the window and the grace expires the authorization and cancels the order once`() {
        val sent = pendingPastWindow()
        support.stubCancel(sent.orderId, 200, order(sent.reference, "canceled", sent.orderId))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired

        support.approval(sent.id).status shouldBe "EXPIRED"
        val cancel = support.cancelRows(sent.id).single()
        cancel.status shouldBe "SENT"
        cancel.remoteRef shouldBe sent.orderId
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo("$ORDERS/${sent.orderId}/cancel"))
                .withHeader("X-Idempotency-Key", equalTo(cancel.reference)),
        )
        support.providerReports(sent.id) shouldBe 0
    }

    @Test
    fun `a pending order inside the grace is not expired`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.reference, "at_terminal", sent.orderId))
        clock.advance(Duration.ofMinutes(2))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.StillPending

        support.approval(sent.id).status shouldBe "PENDING"
        support.cancelRows(sent.id) shouldBe emptyList()
    }

    @Test
    fun `an order authorized after the window and before the recorded expiry still confirms the authorization`() {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        clock.advance(Duration.ofMinutes(4))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Confirmed

        support.approval(sent.id).status shouldBe "AUTHORIZED"
        support.cancelRows(sent.id) shouldBe emptyList()
        support.providerReports(sent.id) shouldBe 0
    }

    @Test
    fun `202 and 409 end the cancel request sent, without failure`() {
        listOf(202 to "at_terminal", 409 to null).forEach { (status, orderStatus) ->
            withClue("$status") {
                val sent = pendingPastWindow()
                support.stubCancel(
                    sent.orderId,
                    status,
                    orderStatus?.let { order(sent.reference, it, sent.orderId) }.orEmpty(),
                )

                checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired

                val row = support.cancelRows(sent.id).single()
                row.status shouldBe "SENT"
                row.lastFailure shouldBe null
                support.cancels(sent.orderId) shouldBe 1
            }
        }
    }

    @Test
    fun `a definitive refusal of the cancellation fails the request and alerts`() {
        val manager =
            iam.createUserWith(
                TestGrant(
                    PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                    ALL,
                ),
            )
        val sent = pendingPastWindow()
        support.stubCancel(sent.orderId, 400)

        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired

        val row = support.cancelRows(sent.id).single()
        row.status shouldBe "FAILED"
        row.lastFailure.shouldNotBeNull() shouldBe "VALIDATION"
        jdbc
            .sql(
                "SELECT body FROM notifications.notification " +
                    "WHERE type = 'notifications.integration-failure' AND recipient_id = :user",
            ).param("user", manager.id.value)
            .query(String::class.java)
            .list()
            .any { it?.contains("falhou (VALIDATION)") == true } shouldBe true
    }

    @Test
    fun `a start request that never left expires without a cancellation`() {
        val id = support.start(expiresIn = Duration.ofMinutes(1))
        support.parkOthers(id)
        clock.advance(Duration.ofMinutes(4))

        checks.check(id) shouldBe TerminalCheckOutcome.Expired

        support.approval(id).status shouldBe "EXPIRED"
        support.cancelRows(id) shouldBe emptyList()
        FakePspServed.count("POST", ORDERS) shouldBe 0
    }

    @Test
    fun `a cancel that timed out is reconciled by the order, and only a canceled order ends it without a resend`() {
        data class Case(
            val name: String,
            val orderBody: (TerminalAuthorizationTestSupport.Sent) -> String,
            val sentAgain: Boolean,
        )
        listOf(
            Case("canceled", { order(it.reference, "canceled", it.orderId) }, false),
            Case("pending", { order(it.reference, "at_terminal", it.orderId) }, true),
            Case("authorized", { authorizedOrder(it.reference, it.orderId) }, true),
        ).forEach { case ->
            withClue(case.name) {
                FakePspTestServer.reset()
                FakePspServed.clear()
                val sent = pendingPastWindow()
                support.stubCancelSlow(sent.orderId)
                checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
                val pending = support.cancelRows(sent.id).single()
                pending.status shouldBe "PENDING"
                requests.find(pending.id)?.inFlight shouldBe true

                support.stubOrder(sent.orderId, case.orderBody(sent))
                support.stubCancel(sent.orderId, 200, order(sent.reference, "canceled", sent.orderId))
                FakePspServed.clear()
                clock.advance(Duration.ofMinutes(2))
                sender.send(pending.id) shouldBe RequestSendOutcome.Sent(sent.orderId)

                val done = support.cancelRows(sent.id).single()
                done.status shouldBe "SENT"
                done.reference shouldBe pending.reference
                FakePspServed.count("POST", "$ORDERS/${sent.orderId}/cancel") shouldBe if (case.sentAgain) 1 else 0
                if (case.sentAgain) {
                    FakePspTestServer.server
                        .findAll(postRequestedFor(urlEqualTo("$ORDERS/${sent.orderId}/cancel")))
                        .map { it.getHeader("X-Idempotency-Key") }
                        .toSet() shouldBe setOf(pending.reference)
                }
            }
        }
    }

    @Test
    fun `a failed query of the order leaves the timed out cancel ambiguous and sends nothing`() {
        val sent = pendingPastWindow()
        support.stubCancelSlow(sent.orderId)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        val pending = support.cancelRows(sent.id).single()
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/${sent.orderId}")).willReturn(aResponse().withStatus(503)),
        )
        FakePspServed.clear()
        clock.advance(Duration.ofMinutes(2))

        sender.send(pending.id).javaClass shouldBe RequestSendOutcome.Retrying::class.java

        support.cancelRows(sent.id).single().status shouldBe "PENDING"
        requests.find(pending.id)?.inFlight shouldBe true
        FakePspServed.count("POST", "$ORDERS/${sent.orderId}/cancel") shouldBe 0
    }

    @Test
    fun `an approval found after the expiry is one PROVIDER discrepancy and the authorization stays EXPIRED`() {
        val sent = pendingPastWindow()
        support.stubCancel(sent.orderId, 409)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.approval(sent.id).status shouldBe "EXPIRED"

        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        clock.advance(Duration.ofMinutes(5))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Discrepancy
        clock.advance(Duration.ofMinutes(5))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.AlreadyConfirmed
        support.parkOthers(sent.id)
        support.dueAt(sent.id, now())
        checks.checkDue()

        support.approval(sent.id).status shouldBe "EXPIRED"
        support.approval(sent.id).providerPaymentId shouldBe null
        support.providerReports(sent.id) shouldBe 1
        val report =
            jdbc
                .sql(
                    "SELECT terminal_id, nsu, reported_by, outcome, result, amount " +
                        "FROM payments.card_authorization_report " +
                        "WHERE authorization_id = :id",
                ).param("id", sent.id.value)
                .query { rs, _ ->
                    listOf(
                        rs.getString("terminal_id"),
                        rs.getString("nsu"),
                        rs.getString("reported_by"),
                        rs.getString("outcome"),
                        rs.getString("result"),
                        rs.getBigDecimal("amount").toPlainString(),
                    )
                }.single()
        report shouldBe listOf(TerminalOperationTestSupport.ALIAS, null, null, "DISCREPANCY", "APPROVED", "50.00")
        support.cancels(sent.orderId) shouldBe 1
    }

    @Test
    fun `an order authorized after an expiry by NotFound is cancelled once and recorded as one discrepancy`() {
        val id = support.start(expiresIn = Duration.ofMinutes(1))
        val reference = support.reference(id)
        val before = FakePspServed.count("POST", ORDERS)
        TerminalOperationTestSupport.stubCreate(reference, order(reference), delayMs = SLOW_MS)
        sender.send(support.requestId(id)).javaClass shouldBe RequestSendOutcome.Retrying::class.java
        FakePspServed.await("POST", ORDERS, before + 1)
        clock.advance(Duration.ofMinutes(4))
        TerminalOperationTestSupport.stubSearch(reference)
        checks.check(id) shouldBe TerminalCheckOutcome.Expired
        support.approval(id).status shouldBe "EXPIRED"
        support.cancelRows(id) shouldBe emptyList()

        // A conciliação grava depois a order que o provedor criou, e a consulta tardia a vê autorizada.
        val orderId = TerminalOperationTestSupport.ORDER_ID
        TerminalOperationTestSupport.stubSearch(reference, order(reference, id = orderId))
        clock.advance(Duration.ofMinutes(2))
        sender.send(support.requestId(id)) shouldBe RequestSendOutcome.Sent(orderId)
        support.stubOrder(orderId, authorizedOrder(reference, orderId))
        support.stubCancel(orderId, 200, order(reference, "canceled", orderId))

        checks.check(id) shouldBe TerminalCheckOutcome.Discrepancy
        checks.check(id) shouldBe TerminalCheckOutcome.AlreadyConfirmed

        support.approval(id).status shouldBe "EXPIRED"
        support.providerReports(id) shouldBe 1
        support.cancelRows(id).single().status shouldBe "SENT"
        support.cancels(orderId) shouldBe 1
    }

    @Test
    fun `after the late notice window the expired authorization is no longer queried`() {
        val sent = pendingPastWindow()
        support.stubCancel(sent.orderId, 409)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.stubOrder(sent.orderId, authorizedOrder(sent.reference, sent.orderId))
        val queries = support.queries(sent.orderId)

        clock.advance(Duration.ofDays(2))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable
        support.queries(sent.orderId) shouldBe queries
        support.providerReports(sent.id) shouldBe 0
    }

    @Test
    fun `a canceled order after the expiry ends the late queries`() {
        val sent = pendingPastWindow()
        support.stubCancel(sent.orderId, 200, order(sent.reference, "canceled", sent.orderId))
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Expired
        support.stubOrder(sent.orderId, order(sent.reference, "canceled", sent.orderId))

        checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable

        support.row(sent.id).lastFinal shouldBe true
        val queries = support.queries(sent.orderId)
        checks.check(sent.id) shouldBe TerminalCheckOutcome.NotApplicable
        support.queries(sent.orderId) shouldBe queries
    }

    private fun TerminalAuthorizationTestSupport.stubCancelSlow(orderId: String) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("$ORDERS/$orderId/cancel")).willReturn(
                aResponse().withStatus(200).withFixedDelay(SLOW_MS).withBody("{}"),
            ),
        )
    }

    private companion object {
        const val SLOW_MS = 4_000
    }
}
