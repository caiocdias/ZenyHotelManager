package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.TerminalCheckTestSupport
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.Executor

/**
 * O Smart POS na conta de ponta a ponta pelo polling, sem webhook (RNF-02, D4 da E22 do M7): o job
 * `payments-terminal-checks` consulta a order aprovada e confirma a intenção, e o `billing` registra o pagamento uma
 * única vez, como pelo webhook. O banco é compartilhado: a verificação do pedido fica a mais atrasada de todas, para o
 * job a tomar primeiro, e o teste só confere as próprias intenções.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class SmartPosReceiptPollingTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val job: TerminalChecksJob,
    @Autowired mockMvc: MockMvc,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired jsonMapper: JsonMapper,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val terminals = TerminalCheckTestSupport(payments, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    /** A verificação da intenção [id] fica a mais atrasada do banco: o job a toma primeiro. */
    private fun firstInLine(id: PaymentIntentId) {
        jdbc
            .sql("UPDATE payments.terminal_operation SET next_check_at = :at WHERE intent_id = :id")
            .param("at", Timestamp.from(Instant.EPOCH))
            .param("id", id.value)
            .update() shouldBe 1
    }

    @Test
    fun `the polling job confirms an approved order and the payment is recorded once with PROVIDER_CONFIRMED`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            smartPos.stubOrder(requested, smartPos.order(requested, "processed", smartPos.approvedPayment()))
            firstInLine(requested.intentId)

            job.run()

            awaitListener(requested.intentId.value) shouldBe "COMPLETED"
            smartPos.queries(requested) shouldBe 1
            val payment = paymentsOf(folio).single()
            payment.method shouldBe "CREDIT_CARD"
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            receipt(requested.id).status shouldBe "RECORDED"
            with(billing) {
                val paid = call(GET, "/api/v1/folios/$folio/payments/${payment.id}", cashier.auth).expect(OK)["card"]
                paid["mode"].asString() shouldBe "SMART_POS"
                paid["terminalId"].asString() shouldBe "POS-1"
                paid["verification"].asString() shouldBe "PROVIDER_CONFIRMED"
            }

            firstInLine(requested.intentId)
            job.run()

            terminals.publications(requested.intentId) shouldBe 1
            paymentsOfIntent(requested.intentId.value) shouldBe 1L
        }

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
    }
}
