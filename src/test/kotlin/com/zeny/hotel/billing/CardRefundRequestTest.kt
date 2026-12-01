package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O estorno de cartão Smart POS pela conta (E24 do M7, H18, Review Focus 4 e 5): o pedido de reembolso integrado da
 * E17 aceita o recebimento Smart POS, só total, com a aprovação de superior; o valor parcial ou o segundo pedido são
 * recusados antes da aprovação e sem gravar; a devolução confirmada pela consulta da order vira uma linha de
 * reembolso de cartão; a recusada encerra o pedido `FAILED` e devolve o valor ao reembolsável.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um cenário por teste
class CardRefundRequestTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired job: TerminalChecksJob,
    @Autowired private val refundChecks: RefundChecks,
    @Autowired mockMvc: MockMvc,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired jsonMapper: JsonMapper,
    @Autowired listener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val sales = SmartPosRefundFixtures(receipts, smartPos, job, jdbc)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, listeners)
    private val billing get() = refunds.billing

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

    private val total = ReceiptRequestFixtures.AMOUNT

    @Test
    fun `a Smart POS refund needs the approval and then asks the provider once and audits both users`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val clerk = refunds.clerk()

        val required =
            with(
                billing,
            ) { refunds.request(paid.folio, paid.payment, total, clerk.auth).problem(403, "APPROVAL_REQUIRED") }
        refunds.requestRows(paid.folio) shouldBe 0L
        sales.refundPosts(paid) shouldBe 0

        val approver = refunds.approver()
        val approval = with(billing) { refunds.approve(clerk, required, approver).expect(201) }
        val response =
            refunds.request(paid.folio, paid.payment, total, clerk.auth, approval["approvalToken"].asString())

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val created = with(billing) { response.expect(201) }
        created["status"].asString() shouldBe "AWAITING_REFUND"
        created["method"].asString() shouldBe "CREDIT_CARD"
        created["requestedBy"].asString() shouldBe clerk.user.id.toString()
        created["approvedBy"].asString() shouldBe approver.user.id.toString()
        sales.refundPosts(paid) shouldBe 1
        refunds.paymentRows(paid.folio) shouldBe 1L
        results.auditActions("billing.refund-request.request", UUID.fromString(created["id"].asString())) shouldBe 1L
    }

    @Test
    fun `a partial amount or a second request is refused before the approval without writing anything`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val clerk = refunds.clerk()
        val manager = refunds.manager()

        with(billing) {
            refunds.request(paid.folio, paid.payment, "50.00", clerk.auth).problem(422, "REFUND_PARTIAL_NOT_SUPPORTED")
        }
        refunds.requestRows(paid.folio) shouldBe 0L
        refunds.request(paid.folio, paid.payment, total, manager.auth).status shouldBe 201

        with(billing) {
            refunds.request(paid.folio, paid.payment, total, clerk.auth).problem(422, "REFUND_PARTIAL_NOT_SUPPORTED")
        }
        refunds.requestRows(paid.folio) shouldBe 1L
        sales.refundPosts(paid) shouldBe 1
    }

    @Test
    fun `the refund confirmed by the order becomes one card REFUND line in the shift of the requester`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val manager = refunds.manager()
        val request = results.ask(paid.folio, paid.payment, total, manager)
        val refundId = results.refundIdOf(request)
        smartPos.stubOrder(paid.requested, sales.refundedOrder(paid))

        refundChecks.check(refundId) shouldBe RefundCheckOutcome.Confirmed
        results.awaitListener(PaymentRefunded::class.java, refundId) shouldBe "COMPLETED"

        val line = results.refundLines(paid.folio).single()
        line.method shouldBe "CREDIT_CARD"
        line.amount shouldBe total
        line.refundOfId shouldBe paid.payment
        line.shiftId shouldBe results.row(request).shiftId
        results.row(request).status shouldBe "RECORDED"
    }

    @Test
    fun `a refund refused by the acquirer fails the request without a line and gives the amount back`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 409, """{"errors":[{"code":"already_refunded"}]}""")
        val manager = refunds.manager()
        val request = results.ask(paid.folio, paid.payment, total, manager)
        val refundId = results.refundIdOf(request)

        refundChecks.check(refundId) shouldBe RefundCheckOutcome.Failed
        results.awaitListener(PaymentRefundFailed::class.java, refundId) shouldBe "COMPLETED"

        results.row(request).status shouldBe "FAILED"
        results.refundLines(paid.folio).size shouldBe 0
        results.view(paid.folio, paid.payment)["refundableAmount"].asString() shouldBe total
        refunds.request(paid.folio, paid.payment, total, manager.auth).status shouldBe 201
    }

    @Test
    fun `a held sale or a provider without a connection is refused before the approval`() {
        val held = sales.paid()
        val open = sales.paid()
        val clerk = refunds.clerk()
        jdbc
            .sql("UPDATE payments.terminal_operation SET held_reason = 'UNKNOWN_STATE' WHERE intent_id = :id")
            .param("id", held.requested.intentId.value)
            .update() shouldBe 1

        with(billing) {
            refunds.request(held.folio, held.payment, total, clerk.auth).problem(422, "PAYMENT_REFUND_NOT_SUPPORTED")
        }
        jdbc.resetFakePspSettings()
        with(billing) {
            refunds
                .request(open.folio, open.payment, total, clerk.auth)
                .problem(422, "PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")
        }

        refunds.requestRows(held.folio) shouldBe 0L
        refunds.requestRows(open.folio) shouldBe 0L
    }
}
