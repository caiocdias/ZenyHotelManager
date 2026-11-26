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
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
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
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O resultado da devolução Pix na conta (D5 da E17 do M7): a devolução confirmada pelo provedor vira exatamente uma
 * linha `REFUND` na forma e com o motivo do pedido, no turno da H4; a reentrega não duplica; um pedido do valor total
 * confirma (o reembolsável exclui o próprio pedido); a recusada encerra o pedido `FAILED` e devolve o valor ao
 * reembolsável; evento sem pedido, com valor diferente ou de pedido já registrado falha, e o de outro destino é
 * ignorado; o `refundable` do recebimento desconta os pedidos em andamento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um cenário por teste
class RefundRequestConfirmationTest(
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
    @Suppress("LongMethod") // a linha, o turno, o saldo, a trilha e a leitura do pedido
    fun `a confirmed refund becomes one REFUND line in the stored shift with the request reason`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "40.00", manager)
        val shift = results.row(request).shiftId

        results.confirmByProvider(request) shouldBe "COMPLETED"

        val line = results.refundLines(folio).single()
        line.method shouldBe "PIX"
        line.amount shouldBe "40.00"
        line.deposit shouldBe false
        line.reason shouldBe "Hóspede desistiu"
        line.refundOfId shouldBe payment
        line.shiftId shouldBe shift
        line.receivedBy shouldBe manager.user.id.value
        val row = results.row(request)
        row.status shouldBe "RECORDED"
        row.refundPaymentId shouldBe line.id
        row.settledAt.shouldNotBeNull()
        with(receipts) { results.shift(shift).expectedOf("PIX") } shouldBe "-40.00"
        billing.balance(folio) shouldBe "-110.00"
        results.auditActions("billing.refund-request.confirm", request) shouldBe 1L
        with(billing) {
            val read = call(GET, "/api/v1/folios/$folio/refund-requests/$request", admin).expect(OK)
            read["status"].asString() shouldBe "RECORDED"
            read["refundPaymentId"].asString() shouldBe line.id.toString()
        }
    }

    @Test
    fun `with the stored shift closed the refund goes to the open shift of the same operator`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "40.00", manager)
        val stored = results.row(request).shiftId
        results.closeShift(stored, manager.auth).status shouldBe OK
        val before = results.shift(stored)
        val current = billing.openShift(manager.auth)

        results.confirmByProvider(request) shouldBe "COMPLETED"

        val line = results.refundLines(folio).single()
        line.shiftId shouldBe current
        line.receivedBy shouldBe manager.user.id.value
        results.row(request).status shouldBe "RECORDED"
        results.shift(stored) shouldBe before
    }

    @Test
    fun `a redelivered event never registers a second line and never fails`() {
        val (folio, payment) = refunds.paidPix(secret)
        val request = results.ask(folio, payment, "40.00", refunds.manager())
        results.confirmByProvider(request) shouldBe "COMPLETED"
        val event = results.refundedEventOf(request)

        results.listeners.on(event)
        results.listeners.on(event)

        results.refundLines(folio).size shouldBe 1
        results.row(request).status shouldBe "RECORDED"
        results.auditActions("billing.refund-request.confirm", request) shouldBe 1L
    }

    @Test
    fun `a request for the full paid amount confirms and registers its line`() {
        val (folio, payment) = refunds.paidPix(secret)
        val request = results.ask(folio, payment, ReceiptRequestFixtures.AMOUNT, refunds.manager())

        results.confirmByProvider(request) shouldBe "COMPLETED"

        results.refundLines(folio).single().amount shouldBe ReceiptRequestFixtures.AMOUNT
        results.row(request).status shouldBe "RECORDED"
        billing.balance(folio) shouldBe "0.00"
    }

    @Test
    fun `a refused refund closes the request FAILED with the code, writes no line and frees the amount`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, ReceiptRequestFixtures.AMOUNT, manager)
        refunds.request(folio, payment, "0.01", manager.auth).status shouldBe 422

        results.refuseByProvider(request) shouldBe "COMPLETED"

        val row = results.row(request)
        row.status shouldBe "FAILED"
        row.failureCode shouldBe "PROVIDER_NOT_DONE"
        row.settledAt.shouldNotBeNull()
        row.refundPaymentId shouldBe null
        results.refundLines(folio).shouldBeEmpty()
        results.auditActions("billing.refund-request.fail", request) shouldBe 1L
        refunds.request(folio, payment, ReceiptRequestFixtures.AMOUNT, manager.auth).status shouldBe CREATED
    }

    @Test
    fun `a redelivered refusal changes nothing, and a refusal of a recorded request fails`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val refused = results.ask(folio, payment, "30.00", manager)
        results.refuseByProvider(refused) shouldBe "COMPLETED"
        val recorded = results.ask(folio, payment, "40.00", manager)
        results.confirmByProvider(recorded) shouldBe "COMPLETED"

        results.listeners.on(results.failedEventOf(refused))

        results.row(refused).status shouldBe "FAILED"
        results.auditActions("billing.refund-request.fail", refused) shouldBe 1L
        shouldThrow<IllegalStateException> { results.listeners.on(results.failedEventOf(recorded)) }
        results.row(recorded).status shouldBe "RECORDED"
        results.refundLines(folio).size shouldBe 1
    }

    @Test
    fun `a confirmation of a request already FAILED is an anomaly and fails, while a recorded one stays silent`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val refused = results.ask(folio, payment, "30.00", manager)
        results.refuseByProvider(refused) shouldBe "COMPLETED"

        shouldThrow<IllegalStateException> { results.listeners.on(results.refundedEventOf(refused)) }

        results.row(refused).status shouldBe "FAILED"
        results.refundLines(folio).shouldBeEmpty()
        val recorded = results.ask(folio, payment, "40.00", manager)
        results.confirmByProvider(recorded) shouldBe "COMPLETED"
        results.listeners.on(results.refundedEventOf(recorded))
        results.refundLines(folio).size shouldBe 1
    }

    @Test
    fun `an event without a request or with another amount fails, and one of another target is ignored`() {
        val (folio, payment) = refunds.paidPix(secret)
        val request = results.ask(folio, payment, "40.00", refunds.manager())
        val event = results.refundedEventOf(request)

        shouldThrow<IllegalStateException> { results.listeners.on(event.copy(refundId = UUID.randomUUID())) }
        shouldThrow<IllegalStateException> { results.listeners.on(results.refundedEventOf(request, "39.00")) }
        shouldThrow<IllegalStateException> {
            results.listeners.on(results.failedEventOf(request).copy(refundId = UUID.randomUUID()))
        }
        results.listeners.on(event.copy(targetType = "reservations.reservation"))

        results.refundLines(folio).shouldBeEmpty()
        results.row(request).status shouldBe "AWAITING_REFUND"
        withClue("o evento certo depois registra") {
            results.listeners.on(event)
            results.refundLines(folio).size shouldBe 1
        }
    }

    @Test
    fun `the refundable of the payment discounts the requests in progress and refunded counts only the lines`() {
        val (folio, payment) = refunds.paidPix(secret)
        val manager = refunds.manager()
        val request = results.ask(folio, payment, "40.00", manager)

        val waiting = results.view(folio, payment)
        waiting["refundedAmount"].asString() shouldBe "0.00"
        waiting["refundableAmount"].asString() shouldBe "110.00"

        results.confirmByProvider(request) shouldBe "COMPLETED"

        val recorded = results.view(folio, payment)
        recorded["refundedAmount"].asString() shouldBe "40.00"
        recorded["refundableAmount"].asString() shouldBe "110.00"

        val refused = results.ask(folio, payment, "30.00", manager)
        results.view(folio, payment)["refundableAmount"].asString() shouldBe "80.00"
        results.refuseByProvider(refused) shouldBe "COMPLETED"
        results.view(folio, payment)["refundableAmount"].asString() shouldBe "110.00"
    }

    private companion object {
        const val OK = RefundResultFixtures.OK
        const val CREATED = RefundResultFixtures.CREATED
    }
}
