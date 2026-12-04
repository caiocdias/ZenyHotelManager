package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundObservation
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O reembolso manual de um recebimento integrado depois da recusa do provedor (E32 do M7, H14 c): o `POST …/refund`
 * aceita o recebimento que o provedor ainda devolveria (`SUPPORTED`) só com a prova da recusa (`refundRequestId`: o
 * pedido de reembolso integrado desta conta e deste recebimento, `FAILED` com a recusa definitiva que o `payments`
 * prova, de valor até o dele), sem pedido em andamento e com a aprovação de sempre. E o pedido parado: o
 * `AWAITING_REFUND` com o pedido ao provedor `FAILED` sai pelo `dismiss` e pela verificação da devolução, com o código
 * como motivo e a trilha do `payments`, e deixa de segurar o acerto.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties = ["zeny.payments.pix-provider=FAKE_PSP", CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por regra
class ManualRefundAfterRefusalTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val provider: PaymentRefunds,
    @Autowired refundListeners: RefundRequestListeners,
    @Autowired private val checks: RefundChecks,
    @Autowired private val billingApi: BillingApi,
    @Autowired private val transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, refundListeners)
    private val billing get() = refunds.billing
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

    private fun manual(
        folio: UUID,
        payment: UUID,
        who: RefundRequestFixtures.Requester,
        proof: UUID?,
        amount: String = MANUAL_AMOUNT,
        approvalToken: String? = null,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/payments/$payment/refund",
            who.auth,
            mapOf("amount" to amount, "reason" to "Devolvido por transferência") +
                mapOf("refundRequestId" to proof?.toString()).filterValues { it != null },
            approvalToken = approvalToken,
        )

    /** Um Pix pago e um pedido de reembolso integrado de [amount] recusado pelo provedor (`PROVIDER_NOT_DONE`). */
    private fun refused(amount: String = ReceiptRequestFixtures.AMOUNT): Triple<UUID, UUID, UUID> {
        val (folio, payment) = refunds.paidPix(secret)
        val request = results.ask(folio, payment, amount, refunds.manager())
        results.refuseByProvider(request) shouldBe "COMPLETED"
        results.row(request).status shouldBe "FAILED"
        return Triple(folio, payment, request)
    }

    private fun refundLines(payment: UUID): List<String> =
        jdbc
            .sql("SELECT amount::text FROM billing.payment WHERE refund_of_id = :id")
            .param("id", payment)
            .query(String::class.java)
            .list()
            .filterNotNull()

    @Test
    fun `the manual refund with the proof of the refusal is recorded and the integrated refund keeps the rest`() {
        val (folio, payment, request) = refused()
        val manager = refunds.manager()

        val response = manual(folio, payment, manager, request)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        with(billing) { response.expect(201)["refundOfPaymentId"].asString() shouldBe payment.toString() }
        refundLines(payment) shouldBe listOf(MANUAL_AMOUNT)
        val rest = "140.00"
        with(billing) {
            refunds.request(folio, payment, "140.01", manager.auth).problem(422, "REFUND_EXCEEDS_REFUNDABLE")
        }
        refunds.request(folio, payment, rest, manager.auth).status shouldBe 201
    }

    @Test
    fun `the manual refund with the proof needs the approval when the user does not cover it`() {
        val (folio, payment, request) = refused()
        val clerk = refunds.clerk()

        val required = with(billing) { manual(folio, payment, clerk, request).problem(403, "APPROVAL_REQUIRED") }
        refundLines(payment) shouldBe emptyList()
        required["action"].asString() shouldBe "billing.payment.refund"
        val approval = with(billing) { refunds.approve(clerk, required, refunds.approver()).expect(201) }

        val response = manual(folio, payment, clerk, request, approvalToken = approval["approvalToken"].asString())

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        refundLines(payment) shouldBe listOf(MANUAL_AMOUNT)
    }

    @Test
    fun `without the proof the integrated payment is still refused and points to the refund requests`() {
        val (folio, payment, _) = refused()

        with(billing) { manual(folio, payment, refunds.manager(), null).problem(422, "REFUND_REQUIRES_PROVIDER") }

        refundLines(payment) shouldBe emptyList()
    }

    @Test
    fun `a proof from another payment, another folio or unknown is an unknown reference`() {
        val (folio, payment, _) = refused()
        val (_, _, foreign) = refused()
        val manager = refunds.manager()

        listOf(foreign, UuidV7.generate()).forEach { proof ->
            withClue(proof) {
                val problem =
                    with(billing) { manual(folio, payment, manager, proof).problem(400, "UNKNOWN_REFUND_REQUEST") }
                problem.toString().contains("refundRequestId") shouldBe true
            }
        }
        refundLines(payment) shouldBe emptyList()
    }

    @Test
    fun `a proof covers only the refused amount across manual refunds`() {
        val (folio, payment, request) = refused("20.00")
        val manager = refunds.manager()

        manual(folio, payment, manager, request, amount = "15.00").status shouldBe 201
        with(billing) {
            manual(folio, payment, manager, request, amount = "5.01").problem(422, "REFUND_REFUSAL_NOT_PROVEN")
        }
        manual(folio, payment, manager, request, amount = "5.00").status shouldBe 201
        with(billing) {
            manual(folio, payment, manager, request, amount = "0.01").problem(422, "REFUND_REFUSAL_NOT_PROVEN")
        }

        refundLines(payment).sorted() shouldBe listOf("15.00", "5.00").sorted()
    }

    @Test
    fun `a request recorded by the provider is not a proof of refusal`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "20.00", manager)
        results.confirmByProvider(request) shouldBe "COMPLETED"
        results.row(request).status shouldBe "RECORDED"

        with(billing) { manual(folio, payment, manager, request).problem(422, "REFUND_REFUSAL_NOT_PROVEN") }

        refundLines(payment) shouldBe listOf("20.00")
    }

    @Test
    fun `a proof above its amount, still awaiting, or seen refunded after the refusal is not a proof`() {
        val (folio, payment, request) = refused("20.00")
        val manager = refunds.manager()

        with(billing) {
            manual(folio, payment, manager, request, amount = "20.01").problem(422, "REFUND_REFUSAL_NOT_PROVEN")
        }
        // O provedor devolveu depois de recusar: a divergência desfaz a prova.
        provider.apply(results.refundIdOf(request), RefundObservation.Refunded, clock.instant())
        with(billing) { manual(folio, payment, manager, request).problem(422, "REFUND_REFUSAL_NOT_PROVEN") }

        val (otherFolio, otherPayment) = refunds.paidPix(secret)
        val awaiting = results.ask(otherFolio, otherPayment, "20.00", manager)
        with(billing) {
            manual(otherFolio, otherPayment, manager, awaiting).problem(422, "REFUND_REQUIRES_PROVIDER")
        }
        refundLines(payment) shouldBe emptyList()
        refundLines(otherPayment) shouldBe emptyList()
    }

    @Test
    fun `a request stuck with the provider request failed leaves by the dismissal and then refunds manually`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        FakePspTestServer.server.stubFor(
            put(urlPathMatching(RefundRequestFixtures.REFUND_PATH)).willReturn(aResponse().withStatus(UNPROCESSABLE)),
        )
        val request = results.ask(folio, payment, ReceiptRequestFixtures.AMOUNT, manager)
        val refundId = results.refundIdOf(request)
        providerRequest(refundId).second shouldBe "FAILED"
        results.row(request).status shouldBe "AWAITING_REFUND"
        shouldThrow<DepositSettlementInProgressException> { settle(folio) }

        val dismissed =
            billing.call(
                POST,
                "/api/v1/payment-provider-requests/${providerRequest(refundId).first}/dismiss",
                asUser(integrationManager()),
            )
        withClue(dismissed.getContentAsString(Charsets.UTF_8)) { dismissed.status shouldBe 200 }
        checks.check(refundId)

        results.awaitListener(PaymentRefundFailed::class.java, refundId) shouldBe "COMPLETED"
        val row = results.row(request)
        row.status shouldBe "FAILED"
        row.failureCode shouldBe "REQUEST_DISMISSED"
        trail("payments.request.dismiss", providerRequest(refundId).first) shouldBe 1
        settle(folio)
        val read =
            with(billing) {
                call(GET, "/api/v1/folios/$folio/refund-requests/$request", manager.auth).expect(200)
            }
        read["failureCode"].asString() shouldBe "REQUEST_DISMISSED"
        val response = manual(folio, payment, manager, request)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
    }

    private fun settle(folio: UUID) =
        checkNotNull(transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) })

    private fun integrationManager(): UUID =
        iam
            .createUserWith(
                TestGrant(
                    PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                    ALL,
                ),
            ).id.value

    private fun providerRequest(refundId: UUID): Pair<UUID, String> =
        jdbc
            .sql("SELECT id, status FROM payments.provider_request WHERE refund_id = :id")
            .param("id", refundId)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }
            .single()

    private fun trail(
        action: String,
        entity: UUID,
    ): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id = :id")
            .param("action", action)
            .param("id", entity.toString())
            .query(Int::class.java)
            .single()

    private companion object {
        const val MANUAL_AMOUNT = "10.00"
        const val UNPROCESSABLE = 422
    }
}
