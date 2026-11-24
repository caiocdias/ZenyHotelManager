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
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O recebimento "a alocar" e a alocação manual (D5 e D6 da E15 do M7): a cobrança paga quando quem pediu não tem
 * turno aberto, ou com a conta encerrada, fica `UNALLOCATED`, visível na lista da conta, sem `Payment`; outro usuário
 * com `billing.payments.receive` a aloca no próprio turno aberto, em nome dele e com trilha; as recusas (sem turno,
 * sem permissão, fora de `UNALLOCATED`, conta encerrada, sem `Idempotency-Key`, id que não é UUID); o evento
 * reentregue junto com a alocação registra um só pagamento. No mesmo contexto dos testes do webhook.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestAllocationTest(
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
    private val billing = receipts.billing
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    @Suppress("LongMethod") // o "a alocar", cada recusa e a alocação com a trilha
    fun `without an open shift the payment waits unallocated and another user allocates it in his own shift`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val (request, confirmedAt) = unallocated(folio, cashier)
            val listed = billing.listAll("/api/v1/folios/$folio/receipt-requests?status=UNALLOCATED")
            listed.map { it["id"].asString() } shouldBe listOf(request.toString())
            listed.single()["confirmedAt"].isNull shouldBe false
            listed.single()["paymentId"].isNull shouldBe true

            val other = cashier()
            allocate(folio, request, other.auth).problem(422, "CASHIER_SHIFT_REQUIRED")
            val reader = iam.createUserWith(TestGrant(definition(BillingPermissions.FOLIOS_READ), ALL))
            allocate(folio, request, asUser(reader.id.value)).problem(403, "PERMISSION_DENIED")
            val shift = billing.openShift(other.auth)
            allocate(folio, request, other.auth, idempotencyKey = null).problem(400, "IDEMPOTENCY_KEY_REQUIRED")
            allocate(folio, "not-a-uuid", other.auth).status shouldBe 400
            allocate(billing.openFolio(), request, other.auth).problem(404, "RECEIPT_REQUEST_NOT_FOUND")
            paymentsOf(folio).shouldBeEmpty()
            receipt(request).status shouldBe "UNALLOCATED"

            val allocated = allocate(folio, request, other.auth).expect(OK)

            allocated["status"].asString() shouldBe "RECORDED"
            val payment = paymentsOf(folio).single()
            allocated["paymentId"].asString() shouldBe payment.id.toString()
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe other.id
            payment.method shouldBe "PIX"
            payment.amount shouldBe AMOUNT
            payment.intentId shouldBe intentOf(request)
            receipt(request).confirmedAt shouldBe confirmedAt
            shift(shift).expectedOf("PIX") shouldBe AMOUNT
            billing.balance(folio) shouldBe "-150.00"
            auditActions("billing.receipt-request.allocate", request) shouldBe 1L
            billing.listAll("/api/v1/folios/$folio/receipt-requests?status=UNALLOCATED").shouldBeEmpty()

            allocate(folio, request, other.auth).problem(409, "RECEIPT_REQUEST_NOT_UNALLOCATED")
            paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `a request still awaiting the payment is not allocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)

            allocate(folio, request, cashier.auth).problem(409, "RECEIPT_REQUEST_NOT_UNALLOCATED")

            receipt(request).status shouldBe "AWAITING_PAYMENT"
            paymentsOf(folio).shouldBeEmpty()
        }

    @Test
    fun `a payment confirmed on a closed folio waits unallocated and is allocated after the folio reopens`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            with(billing) { call(POST, "/api/v1/folios/$folio/close", admin).expect(OK) }

            confirmByWebhook(request, secret) shouldBe "COMPLETED"

            receipt(request).status shouldBe "UNALLOCATED"
            paymentsOf(folio).shouldBeEmpty()
            allocate(folio, request, cashier.auth).problem(409, "FOLIO_CLOSED")
            receipt(request).status shouldBe "UNALLOCATED"

            with(billing) {
                call(POST, "/api/v1/folios/$folio/reopen", admin, mapOf("reason" to "Pix chegou depois")).expect(OK)
            }
            allocate(folio, request, cashier.auth).expect(OK)["status"].asString() shouldBe "RECORDED"
            paymentsOf(folio).single().shiftId shouldBe shift
        }

    @Test
    fun `an event redelivered together with the allocation records one payment and nothing fails`(): Unit =
        with(receipts) {
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val cashier = cashier()
                    val (request, _) = unallocated(folio, cashier)
                    val other = cashier()
                    billing.openShift(other.auth)
                    val event = eventOf(request)
                    val barrier = CyclicBarrier(2)
                    val pool = Executors.newFixedThreadPool(2)
                    val (redelivery, allocation) =
                        try {
                            val redelivery =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        listener.on(event)
                                    },
                                )
                            val allocation =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        allocate(folio, request, other.auth)
                                    },
                                )
                            redelivery.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to
                                allocation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        } finally {
                            pool.shutdownNow()
                        }

                    redelivery shouldBe Unit
                    allocation.status shouldBe OK
                    paymentsOfIntent(intentOf(request)) shouldBe 1L
                    paymentsOf(folio).single().receivedBy shouldBe other.id
                    receipt(request).status shouldBe "RECORDED"
                }
            }
        }

    /**
     * Um pedido de [operator] na conta [folio], com o turno dele fechado antes da confirmação pelo webhook: fica
     * `UNALLOCATED`, sem pagamento. Devolve o id e o instante da confirmação.
     */
    private fun ReceiptRequestFixtures.unallocated(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): Pair<UUID, Instant> {
        val shift = billing.openShift(operator.auth)
        val request = request(folio, operator)
        closeShift(shift, operator).status shouldBe OK
        val before = shift(shift)

        confirmByWebhook(request, secret) shouldBe "COMPLETED"

        val row = receipt(request)
        row.status shouldBe "UNALLOCATED"
        row.paymentId shouldBe null
        paymentsOf(folio).shouldBeEmpty()
        shift(shift) shouldBe before
        return request to row.confirmedAt.shouldNotBeNull()
    }

    private fun MockHttpServletResponse.expect(status: Int): JsonNode = with(billing) { expect(status) }

    private fun MockHttpServletResponse.problem(
        status: Int,
        code: String,
    ): JsonNode = with(billing) { problem(status, code) }

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
        const val TIMEOUT_SECONDS = ReceiptRequestFixtures.TIMEOUT_SECONDS
        const val ROUNDS = 3
    }
}
