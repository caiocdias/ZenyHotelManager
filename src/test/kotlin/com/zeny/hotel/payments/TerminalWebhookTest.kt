package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import java.util.concurrent.Executor

/**
 * O webhook do terminal (D1 da E22 do M7) como gatilho autenticado da consulta que confirma (E18): com o segredo certo,
 * `204`, e a verificação (síncrona no teste) consulta a order no `FAKE_PSP` e confirma a intenção uma única vez, com um
 * `PaymentSucceeded`; o aviso repetido de uma intenção já confirmada consulta de novo (a janela do aviso tardio) mas
 * não
 * confirma outra vez; a order ainda pendente deixa a intenção pendente; o corpo sem `data` ou sem `data.id` é `204`
 * sem consulta. O alvo da intenção não é `billing.folio`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalWebhookTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = TerminalCheckTestSupport(payments, jdbc, clock)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `the right secret answers 204 and the check confirms the approved order once`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))

        val response = mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId))

        response.status shouldBe NO_CONTENT
        response.contentAsString.shouldBeEmpty()
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
        support.publications(sent.intentId) shouldBe 1
        support.cardTransactions(sent.intentId).size shouldBe 1
        support.queries(sent.orderId) shouldBe 1
        val row = support.row(sent.intentId)
        row.checks shouldBe 1
        row.requestedAt shouldBe null
    }

    @Test
    fun `a repeated notice of a confirmed intent queries again and confirms nothing more`() {
        val sent = support.sent()
        val approved = order(sent.orderId, sent.reference, "processed", payment("PAYAAAAAAAAAAAAAAAAA"))
        support.stubOrder(sent.orderId, approved)
        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.publications(sent.intentId) shouldBe 1
        support.cardTransactions(sent.intentId).size shouldBe 1
        support.discrepancyKinds(sent.intentId) shouldBe emptyList()
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `a pending order leaves the intent pending and the notice answered`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal"))

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.queries(sent.orderId) shouldBe 1
        support.publications(sent.intentId) shouldBe 0
        support.row(sent.intentId).requestedAt shouldBe null
    }

    @Test
    fun `a body without data, with null data or without data id is 204 and queries nothing`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))

        listOf(
            """{"type":"order","action":"order.processed"}""",
            """{"type":"order","data":null}""",
            """{"type":"order","data":{}}""",
            """{"type":"order","data":{"id":null}}""",
            "{}",
        ).forEach { body ->
            mockMvc.terminalWebhook(FAKE_PSP, secret, body).status shouldBe NO_CONTENT
        }

        support.queries(sent.orderId) shouldBe 0
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
        support.row(sent.intentId).requestedAt shouldBe null
    }

    private companion object {
        const val NO_CONTENT = 204
    }
}
