package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Executor

/**
 * O "a alocar" e a alocação do reembolso Pix (D5 e D6 da E17 do M7): a devolução confirmada sem turno aberto de quem
 * pediu, ou com a conta encerrada, fica `UNALLOCATED` sem linha e sem mexer em turno fechado; quem tem
 * `billing.payments.refund` a aloca no turno e em nome dele, com a trilha; fora de `UNALLOCATED`, `409`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um cenário por teste
class RefundRequestAllocationTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired receiptListener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, receiptListener)
    private val results = RefundResultFixtures(RefundRequestFixtures(iam, jdbc, receipts), jdbc, provider, listeners)
    private val refunds get() = results.refunds
    private val billing get() = results.billing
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

    @Test
    @Suppress("LongMethod") // o "a alocar", cada recusa e a alocação com a trilha
    fun `without an open shift the refund waits unallocated and another user allocates it in his own shift`() {
        val (folio, payment) = refunds.paidPix(secret)
        val requester = refunds.manager()
        val request = results.ask(folio, payment, "40.00", requester)
        val stored = results.row(request).shiftId
        results.closeShift(stored, requester.auth).status shouldBe OK
        val before = results.shift(stored)

        results.confirmByProvider(request) shouldBe "COMPLETED"

        val unallocated = results.row(request)
        unallocated.status shouldBe "UNALLOCATED"
        unallocated.refundPaymentId shouldBe null
        unallocated.settledAt.shouldNotBeNull()
        results.refundLines(folio).shouldBeEmpty()
        results.shift(stored) shouldBe before
        val listed = billing.listAll("/api/v1/folios/$folio/refund-requests?status=UNALLOCATED")
        listed.map { it["id"].asString() } shouldBe listOf(request.toString())

        val noShift = refunds.manager(openShift = false)
        results
            .allocate(
                folio,
                request,
                noShift.auth,
            ).let { with(billing) { it.problem(422, "CASHIER_SHIFT_REQUIRED") } }
        val clerk = refunds.clerk()
        results.allocate(folio, request, clerk.auth).let { with(billing) { it.problem(403, "PERMISSION_DENIED") } }
        val other = refunds.manager()
        results.allocate(folio, request, other.auth, idempotencyKey = null).let {
            with(billing) { it.problem(400, "IDEMPOTENCY_KEY_REQUIRED") }
        }
        results.allocate(folio, "not-a-uuid", other.auth).status shouldBe 400
        results.allocate(billing.openFolio(), request, other.auth).let {
            with(billing) { it.problem(404, "REFUND_REQUEST_NOT_FOUND") }
        }
        results.row(request).status shouldBe "UNALLOCATED"
        results.refundLines(folio).shouldBeEmpty()

        val allocated = with(billing) { results.allocate(folio, request, other.auth).expect(OK) }

        allocated["status"].asString() shouldBe "RECORDED"
        val line = results.refundLines(folio).single()
        allocated["refundPaymentId"].asString() shouldBe line.id.toString()
        line.shiftId shouldBe results.openShiftOf(other)
        line.receivedBy shouldBe other.user.id.value
        line.method shouldBe "PIX"
        line.amount shouldBe "40.00"
        line.reason shouldBe "Hóspede desistiu"
        line.refundOfId shouldBe payment
        results.row(request).settledAt shouldBe unallocated.settledAt
        results.shift(stored) shouldBe before
        billing.balance(folio) shouldBe "-110.00"
        results.auditActions("billing.refund-request.allocate", request) shouldBe 1L
        billing.listAll("/api/v1/folios/$folio/refund-requests?status=UNALLOCATED").shouldBeEmpty()

        with(billing) { results.allocate(folio, request, other.auth).problem(409, "REFUND_REQUEST_NOT_UNALLOCATED") }
        results.refundLines(folio).size shouldBe 1
    }

    @Test
    fun `a request still awaiting the refund or already failed is not allocated`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val waiting = results.ask(folio, payment, "40.00", manager)
        val failed = results.ask(folio, payment, "30.00", manager)
        results.refuseByProvider(failed) shouldBe "COMPLETED"

        with(billing) {
            results.allocate(folio, waiting, manager.auth).problem(409, "REFUND_REQUEST_NOT_UNALLOCATED")
            results.allocate(folio, failed, manager.auth).problem(409, "REFUND_REQUEST_NOT_UNALLOCATED")
        }

        results.row(waiting).status shouldBe "AWAITING_REFUND"
        results.refundLines(folio).shouldBeEmpty()
    }

    @Test
    fun `a refund confirmed on a closed folio waits unallocated and is allocated after the folio reopens`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "40.00", manager)
        billing.post(folio, billing.codeId("LAUNDRY"), ReceiptRequestFixtures.AMOUNT)
        billing.balance(folio) shouldBe "0.00"
        with(billing) { call(POST, "/api/v1/folios/$folio/close", admin).expect(OK) }

        results.confirmByProvider(request) shouldBe "COMPLETED"

        results.row(request).status shouldBe "UNALLOCATED"
        results.refundLines(folio).shouldBeEmpty()
        with(billing) { results.allocate(folio, request, manager.auth).problem(409, "FOLIO_CLOSED") }
        results.row(request).status shouldBe "UNALLOCATED"

        with(billing) {
            call(POST, "/api/v1/folios/$folio/reopen", admin, mapOf("reason" to "Devolução chegou depois")).expect(OK)
            results.allocate(folio, request, manager.auth).expect(OK)["status"].asString() shouldBe "RECORDED"
        }
        results.refundLines(folio).size shouldBe 1
    }

    @Test
    fun `an unallocated request for the full paid amount is allocated and registers its line`() {
        val (folio, payment) = refunds.paidPix(secret)
        val requester = refunds.manager()
        val request = results.ask(folio, payment, ReceiptRequestFixtures.AMOUNT, requester)
        results.closeShift(results.row(request).shiftId, requester.auth).status shouldBe OK
        results.confirmByProvider(request) shouldBe "COMPLETED"
        results.row(request).status shouldBe "UNALLOCATED"
        val other = refunds.manager()

        with(
            billing,
        ) { results.allocate(folio, request, other.auth).expect(OK)["status"].asString() shouldBe "RECORDED" }

        results.refundLines(folio).single().amount shouldBe ReceiptRequestFixtures.AMOUNT
        billing.balance(folio) shouldBe "0.00"
    }

    private companion object {
        const val OK = RefundResultFixtures.OK
    }
}
