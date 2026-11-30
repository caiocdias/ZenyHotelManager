package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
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
import java.util.UUID

/**
 * O cancelamento, no terminal, da order da intenção Smart POS que venceu (E24 do M7, Review Focus 2 e 3): a intenção
 * que vence com a order enviada grava o pedido `CANCEL_TERMINAL_OPERATION` e o envia logo depois; `200`, `202` e `409`
 * terminam `SENT` (o `409`, sem alerta, e o aprovado achado depois é a divergência da E18); o timeout de leitura se
 * concilia pela consulta da order e repete a mesma chave; a falha definitiva é `FAILED`; sem order enviada, nenhum
 * pedido.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans da verificação e do apoio
class TerminalCancelTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val requests: PaymentProviderRequestStore,
    @Autowired private val sender: PaymentRequestSender,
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

    private fun cancelPath(orderId: String) = "$ORDERS/$orderId/cancel"

    private fun stubCancel(
        orderId: String,
        status: Int,
        body: String = "",
        delayMs: Int = 0,
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(cancelPath(orderId))).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .withFixedDelay(delayMs),
            ),
        )
    }

    /** Enviada, com a order ainda no terminal, e vencida pela verificação (a consulta diz que segue pendente). */
    private fun pendingOrder(): TerminalCheckTestSupport.Sent {
        val sent = support.sent(expiresIn = Duration.ofMinutes(1))
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))
        clock.advance(Duration.ofMinutes(4))
        support.parkOthers(sent.intentId)
        support.dueNow(sent.intentId)
        return sent
    }

    private data class CancelRow(
        val id: UUID,
        val status: ProviderRequestStatus,
        val reference: String,
        val remoteRef: String?,
        val lastFailure: String?,
    )

    private fun cancelRows(intentId: PaymentIntentId): List<CancelRow> =
        jdbc
            .sql(
                "SELECT id, status, idempotency_reference, remote_ref, last_failure FROM payments.provider_request " +
                    "WHERE payment_intent_id = :id AND operation = 'CANCEL_TERMINAL_OPERATION'",
            ).param("id", intentId.value)
            .query { rs, _ ->
                CancelRow(
                    rs.getObject("id", UUID::class.java),
                    ProviderRequestStatus.valueOf(rs.getString("status")),
                    rs.getString("idempotency_reference"),
                    rs.getString("remote_ref"),
                    rs.getString("last_failure"),
                )
            }.list()

    private fun cancelPosts(orderId: String) =
        FakePspTestServer.server.findAll(postRequestedFor(urlEqualTo(cancelPath(orderId))))

    @Test
    fun `an intent that expires with the order sent cancels it at the terminal once, with the request key`() {
        val sent = pendingOrder()
        stubCancel(sent.orderId, 200, order(sent.orderId, sent.reference, "canceled"))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired

        val row = cancelRows(sent.intentId).single()
        row.status shouldBe ProviderRequestStatus.SENT
        row.remoteRef shouldBe sent.orderId
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(cancelPath(sent.orderId)))
                .withHeader("X-Idempotency-Key", equalTo(row.reference))
                .withHeader("x-allow-cancelable-status", equalTo("at_terminal")),
        )
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
    }

    @Test
    fun `202 and 409 end the request sent, without failure`() {
        listOf(202 to "at_terminal", 409 to null).forEach { (status, orderStatus) ->
            FakePspTestServer.reset()
            val sent = pendingOrder()
            stubCancel(sent.orderId, status, orderStatus?.let { order(sent.orderId, sent.reference, it) }.orEmpty())

            checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired

            val row = cancelRows(sent.intentId).single()
            row.status shouldBe ProviderRequestStatus.SENT
            row.lastFailure shouldBe null
            cancelPosts(sent.orderId).size shouldBe 1
        }
    }

    @Test
    fun `a 409 because the guest paid at the last second leaves the late approval as one discrepancy`() {
        val sent = pendingOrder()
        stubCancel(sent.orderId, 409)
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        cancelRows(sent.intentId).single().status shouldBe ProviderRequestStatus.SENT

        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        support.dueNow(sent.intentId)
        checks.checkDue()
        support.dueNow(sent.intentId)
        checks.checkDue()

        support.discrepancyKinds(sent.intentId) shouldBe listOf("CARD_APPROVED_AFTER_FINAL")
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.EXPIRED
        cancelPosts(sent.orderId).size shouldBe 1
    }

    @Test
    fun `a read timeout is reconciled by the order and resent with the same key, never a new one`() {
        val sent = pendingOrder()
        stubCancel(sent.orderId, 200, order(sent.orderId, sent.reference, "canceled"), delayMs = SLOW_MS)

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired

        val pending = cancelRows(sent.intentId).single()
        pending.status shouldBe ProviderRequestStatus.PENDING
        requests.find(pending.id)?.inFlight shouldBe true

        FakePspTestServer.server.resetRequests()
        stubCancel(sent.orderId, 200, order(sent.orderId, sent.reference, "canceled"))
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(sent.orderId)

        val done = cancelRows(sent.intentId).single()
        done.status shouldBe ProviderRequestStatus.SENT
        done.remoteRef shouldBe sent.orderId
        done.reference shouldBe pending.reference
        FakePspTestServer.server
            .findAll(postRequestedFor(urlEqualTo(cancelPath(sent.orderId))))
            .map { it.getHeader("X-Idempotency-Key") }
            .toSet() shouldBe setOf(pending.reference)
    }

    @Test
    fun `a read timeout whose order is already final is recorded sent without a resend`() {
        val sent = pendingOrder()
        stubCancel(sent.orderId, 200, order(sent.orderId, sent.reference, "canceled"), delayMs = SLOW_MS)
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired
        val pending = cancelRows(sent.intentId).single()

        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "canceled"))
        FakePspServed.clear()
        clock.advance(Duration.ofMinutes(2))
        sender.send(pending.id) shouldBe RequestSendOutcome.Sent(sent.orderId)

        cancelRows(sent.intentId).single().status shouldBe ProviderRequestStatus.SENT
        FakePspServed.count("POST", cancelPath(sent.orderId)) shouldBe 0
    }

    @Test
    fun `a definitive refusal fails the request`() {
        val manager =
            iam.createUserWith(
                TestGrant(
                    PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                    ALL,
                ),
            )
        val sent = pendingOrder()
        stubCancel(sent.orderId, 400)

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Expired

        val row = cancelRows(sent.intentId).single()
        row.status shouldBe ProviderRequestStatus.FAILED
        row.lastFailure.shouldNotBeNull() shouldBe "VALIDATION"
        jdbc
            .sql(
                "SELECT body FROM notifications.notification " +
                    "WHERE type = 'notifications.integration-failure' AND recipient_id = :user",
            ).param("user", manager.id.value)
            .query(String::class.java)
            .list() shouldBe listOf("Provedor FAKE_PSP: cancelamento da operação no terminal — falhou (VALIDATION)")
    }

    @Test
    fun `an intent that expires without an order sent asks no cancellation`() {
        val started = support.started(expiresIn = Duration.ofMinutes(1))
        jdbc
            .sql(
                "UPDATE payments.provider_request SET status = 'FAILED', last_failure = 'CAPABILITY_MISSING' " +
                    "WHERE payment_intent_id = :id",
            ).param("id", started.intentId.value)
            .update() shouldBe 1
        clock.advance(Duration.ofMinutes(4))
        support.parkOthers(started.intentId)
        support.dueNow(started.intentId)

        checks.check(started.intentId) shouldBe TerminalCheckOutcome.Expired

        cancelRows(started.intentId) shouldBe emptyList()
    }

    private companion object {
        const val ORDERS = TerminalOperationTestSupport.ORDERS
        const val SLOW_MS = 4_000
    }
}
