package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.PermissionScope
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
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O estorno do cartão TEF pela conta (E25 do M7, H14 c): o pedido de reembolso integrado aceita o recebimento TEF, só
 * total e com a aprovação de superior (`201` com `provider.sending = CLIENT_REPORT` e `provider.expiresAt`); o
 * terminal reporta o resultado do estorno pelo `card-result` do pedido (contrato de duas fases): aprovado vira uma só
 * linha de reembolso, recusado encerra o pedido `FAILED`, aprovado depois do vencimento é `DISCREPANCY`. Quem pediu
 * com aprovação reporta o próprio estorno; o pedido Pix ou Smart POS e o de outra conta não recebem reporte.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = ["zeny.payments.pix-provider=FAKE_PSP", CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um cenário por teste
class TefRefundRequestTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val terminalJob: TerminalChecksJob,
    @Autowired private val expiry: TefExpiryJob,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired listener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, listeners)
    private val billing get() = refunds.billing
    private val total = ReceiptRequestFixtures.AMOUNT
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    /** Uma conta com uma venda TEF de [total] aprovada e registrada; devolve a conta e o recebimento. */
    private fun tefPayment(): Pair<UUID, UUID> {
        val folio = billing.openFolio()
        val payer = receipts.cashier()
        billing.openShift(payer.auth)
        val request =
            with(billing) {
                call(
                    POST,
                    "/api/v1/folios/$folio/receipt-requests",
                    payer.auth,
                    mapOf("method" to "CREDIT_CARD", "amount" to total, "card" to mapOf("mode" to "TEF")),
                ).expect(201).uuid("id")
            }
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$request/card-result",
                payer.auth,
                mapOf("terminalId" to "T-01", "nsu" to newNsu(), "amount" to total, "approved" to true),
            ).expect(200)
        }
        receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
        return folio to receipts.paymentsOf(folio).single().id
    }

    private fun approvedRefund(
        nsu: String = newNsu(),
        amount: String = total,
    ): Map<String, Any?> = mapOf("terminalId" to "T-02", "nsu" to nsu, "amount" to amount, "approved" to true)

    private fun declinedRefund(): Map<String, Any?> =
        mapOf("terminalId" to "T-02", "amount" to total, "approved" to false, "declineCode" to "51")

    private fun cardResult(
        folio: UUID,
        request: Any,
        auth: RequestPostProcessor,
        body: Map<String, Any?>,
        key: String = UUID.randomUUID().toString(),
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/folios/$folio/refund-requests/$request/card-result", auth, body, key)

    /** O pedido do estorno TEF de [folio]/[payment] feito por [who] com a aprovação de um superior. */
    private fun approvedRequest(
        folio: UUID,
        payment: UUID,
        who: RefundRequestFixtures.Requester,
    ): JsonNode {
        val required =
            with(billing) { refunds.request(folio, payment, total, who.auth).problem(403, "APPROVAL_REQUIRED") }
        val token =
            with(billing) { refunds.approve(who, required, refunds.approver()).expect(201)["approvalToken"].asString() }
        val response = refunds.request(folio, payment, total, who.auth, token)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        return with(billing) { response.expect(201) }
    }

    @Test
    fun `a TEF refund needs the approval and then waits for the terminal report, auditing both users`() {
        val (folio, payment) = tefPayment()
        val clerk = refunds.clerk()
        val approver = refunds.approver()

        val required =
            with(billing) { refunds.request(folio, payment, total, clerk.auth).problem(403, "APPROVAL_REQUIRED") }
        refunds.requestRows(folio) shouldBe 0L
        val approval = with(billing) { refunds.approve(clerk, required, approver).expect(201) }
        val response = refunds.request(folio, payment, total, clerk.auth, approval["approvalToken"].asString())

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val created = with(billing) { response.expect(201) }
        created["status"].asString() shouldBe "AWAITING_REFUND"
        created["method"].asString() shouldBe "CREDIT_CARD"
        created["requestedBy"].asString() shouldBe clerk.user.id.toString()
        created["approvedBy"].asString() shouldBe approver.user.id.toString()
        created["provider"]["refundStatus"].asString() shouldBe "REQUESTED"
        created["provider"]["sending"].asString() shouldBe "CLIENT_REPORT"
        created["provider"]["expiresAt"].asString().isNotBlank() shouldBe true
        refunds.paymentRows(folio) shouldBe 1L
        results.auditActions("billing.refund-request.request", UUID.fromString(created["id"].asString())) shouldBe 1L
    }

    @Test
    fun `a partial TEF refund is refused before the approval without writing anything`() {
        val (folio, payment) = tefPayment()
        val clerk = refunds.clerk()

        with(billing) {
            refunds.request(folio, payment, "50.00", clerk.auth).problem(422, "REFUND_PARTIAL_NOT_SUPPORTED")
        }

        refunds.requestRows(folio) shouldBe 0L
        refunds.refundRows(payment) shouldBe 0L
    }

    @Test
    fun `an approved terminal report records exactly one refund line and a replay changes nothing`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)
        val body = approvedRefund()

        val first = cardResult(folio, request, manager.auth, body)
        withClue(first.getContentAsString(Charsets.UTF_8)) { first.status shouldBe 200 }
        with(billing) { first.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"

        val replay = cardResult(folio, request, manager.auth, body)
        with(billing) { replay.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        results.row(request).status shouldBe "RECORDED"
        val lines = results.refundLines(folio)
        lines.size shouldBe 1
        lines.single().shiftId shouldBe results.openShiftOf(manager)
        results.view(folio, payment)["refundableAmount"].asString() shouldBe "0.00"
        events(PaymentRefunded::class.java, request) shouldBe 1
    }

    @Test
    fun `a declined terminal report closes the request as failed and gives the amount back`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)

        val response = cardResult(folio, request, manager.auth, declinedRefund())

        with(billing) { response.expect(200)["outcome"].asString() } shouldBe "DECLINED"
        results.awaitListener(PaymentRefundFailed::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"
        results.row(request).status shouldBe "FAILED"
        results.row(request).failureCode shouldBe "TEF_REFUND_DECLINED"
        results.refundLines(folio).size shouldBe 0
        results.view(folio, payment)["refundableAmount"].asString() shouldBe total
    }

    @Test
    fun `an approved report after the expiry by the job is a discrepancy and records no line`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)
        clock.advance(properties.tef.intentValidity + Duration.ofMinutes(1))
        expiry.run()
        results.awaitListener(PaymentRefundFailed::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"
        results.row(request).status shouldBe "FAILED"

        val response = cardResult(folio, request, manager.auth, approvedRefund())

        with(billing) { response.expect(200)["outcome"].asString() } shouldBe "DISCREPANCY"
        results.row(request).status shouldBe "FAILED"
        results.refundLines(folio).size shouldBe 0
    }

    @Test
    fun `the report of a Pix refund request is 409 REFUND_REQUEST_NOT_TEF and reports nothing`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "20.00", manager)

        with(billing) {
            cardResult(
                folio,
                request,
                manager.auth,
                approvedRefund(amount = "20.00"),
            ).problem(409, "REFUND_REQUEST_NOT_TEF")
        }

        results.row(request).status shouldBe "AWAITING_REFUND"
        reports(request) shouldBe 0L
    }

    @Test
    fun `the report of a Smart POS refund request is 409 REFUND_REQUEST_NOT_TEF and reports nothing`() {
        val sales = SmartPosRefundFixtures(receipts, SmartPosReceiptFixtures(receipts, jdbc), terminalJob, jdbc)
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val manager = refunds.manager()
        val request = results.ask(paid.folio, paid.payment, total, manager)

        with(
            billing,
        ) { cardResult(paid.folio, request, manager.auth, approvedRefund()).problem(409, "REFUND_REQUEST_NOT_TEF") }

        reports(request) shouldBe 0L
    }

    @Test
    fun `the report of a request of another folio is 404`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)
        val other = billing.openFolio()

        with(
            billing,
        ) { cardResult(other, request, manager.auth, approvedRefund()).problem(404, "REFUND_REQUEST_NOT_FOUND") }

        reports(request) shouldBe 0L
    }

    @Test
    fun `who asked with a superior approval reports its own refund and a stranger without the permission is 403`() {
        val (folio, payment) = tefPayment()
        val clerk = refunds.clerk()
        val created = approvedRequest(folio, payment, clerk)
        val request = created["id"].asString()
        val stranger = refunds.clerk()
        val body = approvedRefund()

        with(billing) { cardResult(folio, request, stranger.auth, body).problem(403, "PERMISSION_DENIED") }
        reports(UUID.fromString(request)) shouldBe 0L

        val own = cardResult(folio, request, clerk.auth, body)
        withClue(own.getContentAsString(Charsets.UTF_8)) { own.status shouldBe 200 }
        with(billing) { own.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        // A trilha do reporte registra quem reportou (o solicitante, sem `billing.payments.refund`).
        reportsAuditedBy(clerk.user.id.value) shouldBe 1L
    }

    @Test
    fun `an approved report after the expiry blocks a new integrated request and frees the manual refund`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)
        clock.advance(properties.tef.intentValidity + Duration.ofMinutes(1))
        expiry.run()
        results.awaitListener(PaymentRefundFailed::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"
        val late = cardResult(folio, request, manager.auth, approvedRefund())
        with(billing) { late.expect(200)["outcome"].asString() } shouldBe "DISCREPANCY"

        with(billing) {
            refunds.request(folio, payment, total, manager.auth).problem(422, "PAYMENT_REFUND_NOT_SUPPORTED")
        }
        refunds.requestRows(folio) shouldBe 1L
        val manual =
            billing.call(
                POST,
                "/api/v1/folios/$folio/payments/$payment/refund",
                manager.auth,
                mapOf("amount" to total, "reason" to "Estornado no terminal"),
            )
        withClue(manual.getContentAsString(Charsets.UTF_8)) { manual.status shouldBe 201 }
    }

    @Test
    fun `the report of an operator without folios read is 403 before the request is looked up`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)
        val blind =
            RefundRequestFixtures.Requester(
                iam.createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_REFUND), PermissionScope.ALL),
                ),
            )

        with(billing) {
            cardResult(folio, request, blind.auth, approvedRefund()).problem(403, "PERMISSION_DENIED")
            cardResult(folio, UUID.randomUUID(), blind.auth, approvedRefund()).problem(403, "PERMISSION_DENIED")
        }
        reports(request) shouldBe 0L
    }

    @Test
    fun `a body with an unknown field or a card number is 400 and nothing is reported`() {
        val (folio, payment) = tefPayment()
        val manager = refunds.manager()
        val request = results.ask(folio, payment, total, manager)

        with(billing) {
            cardResult(folio, request, manager.auth, approvedRefund() + ("pan" to "4111111111111111"))
                .problem(400, "VALIDATION_FAILED")
            cardResult(folio, request, manager.auth, approvedRefund(nsu = "4111111111111111"))
                .problem(400, "CARD_NUMBER_NOT_ACCEPTED")
        }

        reports(request) shouldBe 0L
    }

    private fun events(
        type: Class<*>,
        request: UUID,
    ): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :refund",
            ).param("type", type.name)
            .param("refund", "%${results.refundIdOf(request)}%")
            .query(Long::class.java)
            .single()

    /** Quantas entradas da trilha do reporte do estorno TEF o usuário [user] tem (a trilha registra quem reportou). */
    private fun reportsAuditedBy(user: UUID): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry " +
                    "WHERE action = 'payments.refund.card-report' AND user_id = :user",
            ).param("user", user)
            .query(Long::class.java)
            .single()

    private fun reports(request: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.tef_refund_report WHERE refund_id = :id")
            .param("id", results.refundIdOf(request))
            .query(Long::class.java)
            .single()

    private companion object {
        const val NSU_LENGTH = 14
    }
}
