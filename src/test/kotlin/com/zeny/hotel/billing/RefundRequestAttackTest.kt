package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.infrastructure.RefundChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.LimitValue
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O ataque do testador à E17 do M7: o limite `maxAmount` conta os pedidos em andamento (no pedido e no reembolso
 * manual); a confirmação e a recusa chegam pelo job de verificação do `payments` contra o WireMock (não pelo `apply`
 * direto); a recusa concorrente com a alocação e com a confirmação nunca deixa linha e `FAILED` juntas; o campo
 * desconhecido do corpo é ignorado; o motivo livre fica fora da trilha do pedido.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um cenário por teste
class RefundRequestAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val job: RefundChecksJob,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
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

    /** Quem reembolsa só até [ceiling] por recebimento (limite `maxAmount` finito), com o caixa aberto. */
    private fun limited(ceiling: String): RefundRequestFixtures.Requester =
        RefundRequestFixtures
            .Requester(
                iam.createUserWith(
                    TestGrant(definition(BillingPermissions.FOLIOS_READ), ALL),
                    TestGrant(definition(BillingPermissions.CASHIER_OPERATE), ALL),
                    TestGrant(
                        definition(BillingPermissions.PAYMENTS_REFUND),
                        ALL,
                        mapOf(BillingPermissions.MAX_AMOUNT to LimitValue.Max(Money.of(ceiling).amount)),
                    ),
                ),
            ).also { billing.openShift(it.auth) }

    @Test
    fun `the maxAmount limit counts the requests in progress, so a second of 60 under 100 needs approval`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = limited("100.00")

        refunds.request(folio, payment, "60.00", manager.auth).status shouldBe 201
        val required =
            with(billing) { refunds.request(folio, payment, "60.00", manager.auth).problem(403, "APPROVAL_REQUIRED") }

        required["limit"]["key"].asString() shouldBe "maxAmount"
        required["limit"]["amount"].asString().toBigDecimal().compareTo("120.00".toBigDecimal()) shouldBe 0
        refunds.requestRows(folio) shouldBe 1L
        refunds.puts() shouldBe 1

        val approval = with(billing) { refunds.approve(manager, required, refunds.approver()).expect(201) }
        val approved = refunds.request(folio, payment, "60.00", manager.auth, approval["approvalToken"].asString())

        withClue(approved.getContentAsString(Charsets.UTF_8)) { approved.status shouldBe 201 }
        refunds.requestRows(folio) shouldBe 2L
    }

    @Test
    fun `a cumulative total exactly at the limit passes alone and one cent more asks for approval`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = limited("100.00")

        refunds.request(folio, payment, "40.00", manager.auth).status shouldBe 201
        refunds.request(folio, payment, "60.00", manager.auth).status shouldBe 201
        refunds.request(folio, payment, "0.01", manager.auth).let {
            with(billing) { it.problem(403, "APPROVAL_REQUIRED") }["limit"]["amount"]
                .asString()
                .toBigDecimal()
                .compareTo("100.01".toBigDecimal()) shouldBe 0
        }
        refunds.requestRows(folio) shouldBe 2L
    }

    @Test
    fun `a manual refund under a finite limit also counts the requests in progress`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = limited("100.00")
        refunds.request(folio, payment, "60.00", manager.auth).status shouldBe 201

        val manual =
            billing.call(
                POST,
                "/api/v1/folios/$folio/payments/$payment/refund",
                manager.auth,
                mapOf("amount" to "60.00", "reason" to "Maquininha"),
            )

        val required = with(billing) { manual.problem(403, "APPROVAL_REQUIRED") }
        required["limit"]["amount"].asString().toBigDecimal().compareTo("120.00".toBigDecimal()) shouldBe 0
        refunds.refundRows(payment) shouldBe 1L
    }

    @Test
    fun `an unknown field in the body is ignored and cannot set the state, the deposit or the folio`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()

        val response =
            refunds.requestBody(
                folio,
                mapOf(
                    "paymentId" to payment,
                    "amount" to "10.00",
                    "reason" to "Motivo",
                    "status" to "RECORDED",
                    "deposit" to true,
                    "folioId" to UUID.randomUUID(),
                    "campoQueNaoExiste" to "x",
                ),
                manager.auth,
            )

        val created = with(billing) { response.expect(201) }
        created["status"].asString() shouldBe "AWAITING_REFUND"
        created["deposit"].asBoolean() shouldBe false
        created["folioId"].asString() shouldBe folio.toString()
        refunds.requestRows(folio) shouldBe 1L
    }

    @Test
    fun `the job confirms the refund the provider reports as DEVOLVIDO and the request is recorded once`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "40.00", manager)
        stubProviderStatus(request, "DEVOLVIDO")
        makeDue(request)

        job.run()

        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(request)) shouldBe
            "COMPLETED"
        results.row(request).status shouldBe "RECORDED"
        results.refundLines(folio).single().amount shouldBe "40.00"
        results.auditActions("billing.refund-request.confirm", request) shouldBe 1L

        // Outra rodada do job (devolução já final) não registra uma segunda linha.
        makeDue(request)
        job.run()
        results.refundLines(folio).size shouldBe 1
    }

    @Test
    fun `the job refusing the refund as NAO_REALIZADO fails the request, writes no line and frees the amount`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, ReceiptRequestFixtures.AMOUNT, manager)
        stubProviderStatus(request, "NAO_REALIZADO")
        makeDue(request)

        job.run()

        results.awaitListener(
            PaymentRefundFailed::class.java,
            results.refundIdOf(request),
        ) shouldBe "COMPLETED"
        val row = results.row(request)
        row.status shouldBe "FAILED"
        row.failureCode shouldBe "PROVIDER_NOT_DONE"
        results.refundLines(folio).shouldBeEmpty()
        refunds.request(folio, payment, ReceiptRequestFixtures.AMOUNT, manager.auth).status shouldBe 201
    }

    @Test
    fun `a refusal racing the allocation of an unallocated request never records and fails together`() {
        repeat(ROUNDS) { round ->
            withClue("rodada $round") {
                val (folio, payment) = refunds.paidPix(secret)
                val requester = refunds.manager()
                val request = results.ask(folio, payment, "40.00", requester)
                results.closeShift(results.row(request).shiftId, requester.auth).status shouldBe 200
                results.confirmByProvider(request) shouldBe "COMPLETED"
                val other = refunds.manager()
                val event = results.failedEventOf(request)
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                val allocation =
                    try {
                        val refusal =
                            pool.submit(
                                Callable {
                                    barrier.await(WAIT, TimeUnit.SECONDS)
                                    runCatching { results.listeners.on(event) }
                                },
                            )
                        val allocate =
                            pool.submit(
                                Callable {
                                    barrier.await(WAIT, TimeUnit.SECONDS)
                                    results.allocate(folio, request, other.auth)
                                },
                            )
                        // A recusa de um pedido "a alocar" ou registrado é anomalia: falha em qualquer ordem.
                        refusal.get(WAIT, TimeUnit.SECONDS).isFailure shouldBe true
                        allocate.get(WAIT, TimeUnit.SECONDS)
                    } finally {
                        pool.shutdownNow()
                    }

                allocation.status shouldBe 200
                results.row(request).status shouldBe "RECORDED"
                results.refundLines(folio).size shouldBe 1
            }
        }
    }

    @Test
    fun `a confirmation racing a refusal leaves one line recorded or a failed request, never both`() {
        repeat(ROUNDS) { round ->
            withClue("rodada $round") {
                val (folio, payment) = refunds.paidPix(secret)
                val requester = refunds.manager()
                val request = results.ask(folio, payment, "40.00", requester)
                val confirmed = results.refundedEventOf(request)
                val refused = results.failedEventOf(request)
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val outcomes =
                        listOf<() -> Unit>({ results.listeners.on(confirmed) }, { results.listeners.on(refused) })
                            .map { call ->
                                pool.submit(
                                    Callable {
                                        barrier.await(WAIT, TimeUnit.SECONDS)
                                        runCatching { call() }
                                    },
                                )
                            }.map { it.get(WAIT, TimeUnit.SECONDS) }
                    // A confirmação depois da recusa não faz nada; a recusa depois da confirmação falha (anomalia).
                    withClue("$outcomes") { outcomes.any { it.isSuccess } shouldBe true }
                } finally {
                    pool.shutdownNow()
                }

                val lines = results.refundLines(folio).size
                when (val status = results.row(request).status) {
                    "RECORDED" -> lines shouldBe 1
                    "FAILED" -> lines shouldBe 0
                    else -> error("situação inesperada $status")
                }
            }
        }
    }

    @Test
    fun `the free text reason stays out of the request audit trail, view and list`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val response = refunds.request(folio, payment, "40.00", manager.auth, reason = "Motivo-Secreto-8841")
        val request = with(billing) { response.expect(201).uuid("id") }
        results.confirmByProvider(request) shouldBe "COMPLETED"

        val trail =
            jdbc
                .sql(
                    "SELECT coalesce(before_state::text, '') || coalesce(after_state::text, '') " +
                        "FROM audit.audit_entry " +
                        "WHERE entity_type = 'billing.refund-request' AND entity_id = :id",
                ).param("id", request.toString())
                .query(String::class.java)
                .list()
        withClue("trilha do pedido") { trail.isNotEmpty() shouldBe true }
        trail.forEach { it shouldNotContain "Motivo-Secreto-8841" }
        with(billing) {
            call(GET, "/api/v1/folios/$folio/refund-requests/$request", admin)
                .getContentAsString(Charsets.UTF_8) shouldNotContain "Motivo-Secreto-8841"
            call(GET, "/api/v1/folios/$folio/refund-requests", admin)
                .getContentAsString(Charsets.UTF_8) shouldNotContain "Motivo-Secreto-8841"
        }
    }

    /** O `GET` da devolução do pedido [request] no WireMock responde [status] (o id, o `rtrId` e o valor do pedido). */
    private fun stubProviderStatus(
        request: UUID,
        status: String,
    ) {
        val refund = results.refundIdOf(request)
        val reference =
            jdbc
                .sql("SELECT reference FROM payments.refund WHERE id = :id")
                .param("id", refund)
                .query(String::class.java)
                .single()
        val endToEndId =
            jdbc
                .sql(
                    "SELECT i.end_to_end_id FROM payments.refund r JOIN payments.payment_intent i " +
                        "ON i.id = r.intent_id WHERE r.id = :id",
                ).param("id", refund)
                .query(String::class.java)
                .single()
        val amount =
            jdbc
                .sql("SELECT amount FROM billing.refund_request WHERE id = :id")
                .param("id", request)
                .query(BigDecimal::class.java)
                .single()
        FakePspTestServer.stubRefundStatus(
            endToEndId,
            reference,
            FakePspTestServer.refund(reference, RefundRequestFixtures.RETURN_ID, amount.toPlainString(), status),
        )
    }

    /** Só a devolução do pedido [request] está devida para o job (as de outros testes ficam longe). */
    private fun makeDue(request: UUID) {
        jdbc
            .sql("UPDATE payments.refund_check SET next_check_at = :far")
            .param("far", Timestamp.from(clockNow().plus(Duration.ofDays(FAR_DAYS))))
            .update()
        jdbc
            .sql("UPDATE payments.refund_check SET next_check_at = :at WHERE refund_id = :id")
            .param("at", Timestamp.from(clockNow().minusSeconds(1)))
            .param("id", results.refundIdOf(request))
            .update() shouldBe 1
    }

    private fun clockNow(): Instant = clock.instant()

    private companion object {
        const val WAIT = 30L
        const val ROUNDS = 5
        const val FAR_DAYS = 3650L
    }
}
