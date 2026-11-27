package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.IDEMPOTENT_REPLAYED_HEADER
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O pedido de reembolso integrado na conta (D1 a D4 da E17 do M7) contra o `FAKE_PSP` no WireMock: o `POST` de um Pix
 * confirmado com step-up e `Idempotency-Key` grava o pedido e a devolução sem criar linha em `billing.payment`; o
 * reembolsável conta os pedidos em andamento (também no reembolso manual e com pedidos simultâneos); as recusas não
 * gravam nada nem enviam `PUT`; a entrada estrita; o provedor fora do ar; a leitura.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "LargeClass", "TooManyFunctions") // cenários de ponta a ponta
class RefundRequestsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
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

    @Test
    @Suppress("LongMethod") // a chave, o step-up, o envio, a trilha e o replay
    fun `a refund request needs the key and approval, then sends one PUT, audits both users and writes no payment`() {
        val (folio, payment) = refunds.paidPix(secret)
        val clerk = refunds.clerk()
        val paymentsBefore = refunds.paymentRows(folio)

        refunds
            .request(folio, payment, "40.00", clerk.auth, idempotencyKey = null)
            .let { with(billing) { it.problem(400, "IDEMPOTENCY_KEY_REQUIRED") } }
        val required =
            with(billing) {
                refunds.request(folio, payment, "40.00", clerk.auth).problem(403, "APPROVAL_REQUIRED")
            }
        required["action"].asString() shouldBe "billing.payment.refund"
        required["permission"].asString() shouldBe "billing.payments.refund"
        required["resourceRef"].asString() shouldBe "billing.payment:$payment"
        refunds.requestRows(folio) shouldBe 0L
        refunds.refundRows(payment) shouldBe 0L
        refunds.puts() shouldBe 0

        val approver = refunds.approver()
        val approval = with(billing) { refunds.approve(clerk, required, approver).expect(201) }
        val approvalId = UUID.fromString(approval["approvalId"].asString())
        val key = UuidV7.generate().toString()
        val response =
            refunds.request(
                folio,
                payment,
                "40.00",
                clerk.auth,
                approval["approvalToken"].asString(),
                key,
                "Hóspede desistiu-Marcador",
            )

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val created = with(billing) { response.expect(201) }
        response.getHeader("Location").shouldNotBeNull() shouldContain
            "/api/v1/folios/$folio/refund-requests/${created["id"].asString()}"
        created["folioId"].asString() shouldBe folio.toString()
        created["paymentId"].asString() shouldBe payment.toString()
        created["method"].asString() shouldBe "PIX"
        created["amount"].asString() shouldBe "40.00"
        created["deposit"].asBoolean() shouldBe false
        created["status"].asString() shouldBe "AWAITING_REFUND"
        created["requestedBy"].asString() shouldBe clerk.user.id.toString()
        created["approvalId"].asString() shouldBe approvalId.toString()
        created["approvedBy"].asString() shouldBe approver.user.id.toString()
        created["settledAt"].isNull shouldBe true
        created["failureCode"].isNull shouldBe true
        created["refundPaymentId"].isNull shouldBe true
        created["provider"]["refundStatus"].asString() shouldBe "REQUESTED"
        created["provider"]["sending"].asString() shouldBe "SENT"
        created.has("reason") shouldBe false
        response.getContentAsString(Charsets.UTF_8) shouldNotContain "Marcador"
        refunds.puts() shouldBe 1
        refunds.paymentRows(folio) shouldBe paymentsBefore
        refunds.requestRows(folio) shouldBe 1L

        val entries =
            jdbc
                .sql(
                    "SELECT entity_type, user_id, after_state::text FROM audit.audit_entry " +
                        "WHERE approval_id = :id",
                ).param("id", approvalId)
                .query { rs, _ -> Triple(rs.getString(1), rs.getObject(2, UUID::class.java), rs.getString(3)) }
                .list()
        entries.map { it.first }.toSet() shouldBe setOf("billing.refund-request", "iam.approval")
        entries.count { it.first == "billing.refund-request" } shouldBe 1
        entries.forEach { it.second shouldBe clerk.user.id.value }
        entries.forEach { it.third.orEmpty() shouldNotContain "Marcador" }

        val replay =
            refunds.request(
                folio,
                payment,
                "40.00",
                clerk.auth,
                approval["approvalToken"].asString(),
                key,
                "Hóspede desistiu-Marcador",
            )
        replay.getHeader(IDEMPOTENT_REPLAYED_HEADER) shouldBe "true"
        replay.getContentAsString(Charsets.UTF_8) shouldBe response.getContentAsString(Charsets.UTF_8)
        refunds.puts() shouldBe 1
        refunds.requestRows(folio) shouldBe 1L
    }

    @Test
    fun `an amount above what is refundable counting the requests in progress is refused`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()

        refunds.request(folio, payment, "150.01", manager.auth).let {
            with(billing) { it.problem(422, "REFUND_EXCEEDS_REFUNDABLE") }
        }
        refunds.request(folio, payment, "100.00", manager.auth).status shouldBe 201
        refunds.request(folio, payment, "50.01", manager.auth).let {
            with(billing) { it.problem(422, "REFUND_EXCEEDS_REFUNDABLE") }
        }
        refunds.request(folio, payment, "50.00", manager.auth).status shouldBe 201

        refunds.requestRows(folio) shouldBe 2L
        refunds.puts() shouldBe 2
    }

    @Test
    fun `two simultaneous requests that together pass the paid amount give one 201 and one 422`() {
        val (folio, payment) = refunds.paidPix(secret)
        val first = refunds.manager()
        val second = refunds.manager()
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)

        val responses =
            try {
                listOf(first, second)
                    .map { who ->
                        pool.submit(
                            Callable {
                                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                refunds.request(folio, payment, "100.00", who.auth)
                            },
                        )
                    }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        responses.map { it.status }.sorted() shouldBe listOf(201, 422)
        refunds.requestRows(folio) shouldBe 1L
        refunds.puts() shouldBe 1
    }

    @Test
    fun `a manual refund of an integrated Pix with a request in progress is refused whatever the amount`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        refunds.request(folio, payment, "100.00", manager.auth).status shouldBe 201

        fun manual(amount: String): MockHttpServletResponse =
            billing.call(
                POST,
                "/api/v1/folios/$folio/payments/$payment/refund",
                manager.auth,
                mapOf("amount" to amount, "reason" to "Devolvido no maquininha"),
            )

        // H14 c: a forma vem antes do reembolsável; o limite cumulativo do manual deixa de ser alcançável.
        with(billing) {
            manual("50.01").problem(422, "REFUND_REQUIRES_PROVIDER")
            manual("50.00").problem(422, "REFUND_REQUIRES_PROVIDER")
        }
        refunds.refundRows(payment) shouldBe 1L
    }

    @Test
    @Suppress("LongMethod") // uma recusa por regra, com a prova de que nada foi gravado nem enviado
    fun `payments that cannot go through the provider and the other refusals write nothing and send no PUT`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val manual = cashPayment(folio)
        val refundLine = manualRefund(folio, manual, manager)
        val (otherFolio, otherPayment) = refunds.paidPix(secret)
        val closed = billing.openFolio()
        billing.call(POST, "/api/v1/folios/$closed/close", billing.admin).let { with(billing) { it.expect(200) } }
        val noShift = refunds.manager(openShift = false)

        with(billing) {
            refunds.request(folio, manual, "5.00", manager.auth).problem(422, "REFUND_REQUEST_NOT_INTEGRATED")
            refunds.request(folio, refundLine, "1.00", manager.auth).problem(422, "PAYMENT_NOT_REFUNDABLE")
            val unknown =
                refunds
                    .request(
                        folio,
                        UuidV7.generate(),
                        "1.00",
                        manager.auth,
                    ).problem(400, "UNKNOWN_PAYMENT")
            unknown["errors"][0]["field"].asString() shouldBe "paymentId"
            refunds.request(folio, otherPayment, "1.00", manager.auth).problem(400, "UNKNOWN_PAYMENT")
            refunds.request(closed, payment, "1.00", manager.auth).problem(409, "FOLIO_CLOSED")
            refunds.request(folio, payment, "1.00", noShift.auth).problem(422, "CASHIER_SHIFT_REQUIRED")
            refunds.request(UUID.randomUUID(), payment, "1.00", manager.auth).problem(404, "FOLIO_NOT_FOUND")
            jdbc.resetFakePspSettings()
            refunds
                .request(folio, payment, "1.00", manager.auth)
                .problem(422, "PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")
        }

        refunds.requestRows(folio) shouldBe 0L
        refunds.requestRows(otherFolio) shouldBe 0L
        refunds.requestRows(closed) shouldBe 0L
        refunds.refundRows(payment) shouldBe 0L
        refunds.puts() shouldBe 0
    }

    @Test
    fun `a refused request after the approval gives the approval token back with the rolled back transaction`() {
        val (folio, payment) = refunds.paidPix(secret)
        val clerk = refunds.clerk()
        val required =
            with(billing) { refunds.request(folio, payment, "20.00", clerk.auth).problem(403, "APPROVAL_REQUIRED") }
        val approval = with(billing) { refunds.approve(clerk, required, refunds.approver()).expect(201) }
        val token = approval["approvalToken"].asString()
        jdbc.resetFakePspSettings()

        with(billing) {
            refunds
                .request(folio, payment, "20.00", clerk.auth, token)
                .problem(422, "PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED")
        }
        iam.enableFakePsp()
        val retried = refunds.request(folio, payment, "20.00", clerk.auth, token)

        // O consumo do token volta junto com a transação: o mesmo token ainda vale depois da recusa.
        withClue(retried.getContentAsString(Charsets.UTF_8)) { retried.status shouldBe 201 }
    }

    @Test
    @Suppress("LongMethod") // cada entrada ilegal, nenhuma gravada
    fun `the input is strict and nothing is written`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()

        fun refused(
            body: Map<String, Any?>,
            field: String,
        ) = withClue("$body") {
            val response = refunds.requestBody(folio, body, manager.auth)
            response.status shouldBe 400
            response.getContentAsString(Charsets.UTF_8) shouldContain "\"$field\""
        }

        val ok = mapOf("paymentId" to payment, "amount" to "10.00", "reason" to "Motivo")
        refused(ok + ("amount" to "10.001"), "amount")
        refused(ok + ("amount" to "0.00"), "amount")
        refused(ok + ("amount" to "-1.00"), "amount")
        refused(ok + ("amount" to "dez"), "amount")
        refused(ok + ("amount" to 10), "amount")
        refused(ok - "amount", "amount")
        refused(ok + ("paymentId" to "not-a-uuid"), "paymentId")
        refused(ok - "paymentId", "paymentId")
        refused(ok - "reason", "reason")
        refused(ok + ("reason" to ""), "reason")
        refused(ok + ("reason" to "   "), "reason")
        refused(ok + ("reason" to "x".repeat(201)), "reason")
        refunds.requestBody(folio, ok + ("reason" to "x".repeat(200)), manager.auth).status shouldBe 201
        refunds.requestRows(folio) shouldBe 1L
        refunds.puts() shouldBe 1

        with(billing) {
            call(GET, "/api/v1/folios/$folio/refund-requests?status=NOPE", billing.admin).expect(400)
            call(GET, "/api/v1/folios/$folio/refund-requests?cursor=lixo", billing.admin).problem(400, "INVALID_CURSOR")
            call(GET, "/api/v1/folios/not-a-uuid/refund-requests", billing.admin).expect(400)
        }
    }

    @Test
    fun `with the provider down at the send the request is created with the sending pending`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        FakePspTestServer.server.resetMappings()
        FakePspTestServer.stubAny(SERVICE_UNAVAILABLE)

        val response = refunds.request(folio, payment, "30.00", manager.auth)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        val created = with(billing) { response.expect(201) }
        created["status"].asString() shouldBe "AWAITING_REFUND"
        created["provider"]["sending"].asString() shouldBe "PENDING"
        created["provider"]["refundStatus"].asString() shouldBe "REQUESTED"
        with(billing) {
            call(GET, "/api/v1/folios/$folio/refund-requests/${created["id"].asString()}", billing.admin)
                .expect(200)["provider"]["sending"]
                .asString() shouldBe "PENDING"
        }
    }

    @Test
    @Suppress("LongMethod") // a lista, o filtro, a página, a leitura e as recusas
    fun `the list filters by status, a request is read by its folio only and reading needs billing folios read`() {
        val (folio, payment) = refunds.paidPix(secret)
        val (otherFolio, _) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val first = with(billing) { refunds.request(folio, payment, "10.00", manager.auth).expect(201).uuid("id") }
        val second = with(billing) { refunds.request(folio, payment, "20.00", manager.auth).expect(201).uuid("id") }
        jdbc
            .sql(
                "UPDATE billing.refund_request SET status = 'FAILED', settled_at = now(), failure_code = 'REFUSED', " +
                    "version = version + 1 WHERE id = :id",
            ).param("id", first)
            .update()

        with(billing) {
            val all = call(GET, "/api/v1/folios/$folio/refund-requests", admin).expect(200)
            all["items"].values().map { it["id"].asString() } shouldBe listOf(first.toString(), second.toString())
            val failed = call(GET, "/api/v1/folios/$folio/refund-requests?status=FAILED", admin).expect(200)
            failed["items"].values().map { it["id"].asString() } shouldBe listOf(first.toString())
            failed["items"][0]["failureCode"].asString() shouldBe "REFUSED"
            val awaiting = call(GET, "/api/v1/folios/$folio/refund-requests?status=AWAITING_REFUND", admin).expect(200)
            awaiting["items"].values().map { it["id"].asString() } shouldBe listOf(second.toString())
            val page = call(GET, "/api/v1/folios/$folio/refund-requests?limit=1", admin).expect(200)
            page["items"].size() shouldBe 1
            page["nextCursor"].isNull shouldBe false
            call(GET, "/api/v1/folios/$otherFolio/refund-requests", admin).expect(200)["items"].size() shouldBe 0

            call(GET, "/api/v1/folios/$folio/refund-requests/$second", admin).expect(200)["amount"].asString() shouldBe
                "20.00"
            call(GET, "/api/v1/folios/$otherFolio/refund-requests/$second", admin)
                .problem(404, "REFUND_REQUEST_NOT_FOUND")
            call(GET, "/api/v1/folios/$folio/refund-requests/${UuidV7.generate()}", admin)
                .problem(404, "REFUND_REQUEST_NOT_FOUND")
            val blind = iam.createUserWith(TestGrant(definition(BillingPermissions.PAYMENTS_RECEIVE), ALL))
            call(GET, "/api/v1/folios/$folio/refund-requests", asUser(blind.id.value)).problem(403, "PERMISSION_DENIED")
            call(GET, "/api/v1/folios/$folio/refund-requests/$second", asUser(blind.id.value))
                .problem(403, "PERMISSION_DENIED")
        }
    }

    private fun cashPayment(folio: UUID): UUID {
        val payer =
            asUser(
                iam
                    .createUserWith(
                        TestGrant(definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
                        TestGrant(definition(BillingPermissions.CASHIER_OPERATE), ALL),
                    ).id.value,
            )
        billing.openShift(payer)
        return with(billing) {
            call(POST, "/api/v1/folios/$folio/payments", payer, mapOf("method" to "CASH", "amount" to "20.00"))
                .expect(201)
                .uuid("id")
        }
    }

    private fun manualRefund(
        folio: UUID,
        payment: UUID,
        who: RefundRequestFixtures.Requester,
    ): UUID =
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/payments/$payment/refund",
                who.auth,
                mapOf("amount" to "5.00", "reason" to "Troco devolvido"),
            ).expect(201).uuid("id")
        }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val SERVICE_UNAVAILABLE = 503
    }
}
