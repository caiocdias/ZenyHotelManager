package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.infrastructure.PixChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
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
 * O registro do recebimento Pix pelo `PaymentSucceeded` (D4 da E15 do M7) no turno da H4: a cobrança paga no
 * `FAKE_PSP` e confirmada pelo webhook ou pelo job de polling vira exatamente um `Payment` `PIX` no turno guardado (ou,
 * fechado ele, no turno aberto do mesmo operador), em nome de quem pediu, somado ao esperado do turno e ao saldo; a
 * reentrega não duplica; a intenção sem pedido e sem pagamento continua falhando; a `MANUAL` é ignorada; o evento com
 * valor diferente do pedido falha sem registrar. No mesmo contexto dos testes do webhook (`SynchronousPixChecks`).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestConfirmationTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val job: PixChecksJob,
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
    fun `a charge confirmed by the webhook becomes one PIX payment in the stored shift, by whom asked`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)

            confirmByWebhook(request, secret) shouldBe "COMPLETED"

            val payment = paymentsOf(folio).single()
            payment.method shouldBe "PIX"
            payment.amount shouldBe AMOUNT
            payment.deposit shouldBe false
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            payment.intentId shouldBe intentOf(request)
            val row = receipt(request)
            row.status shouldBe "RECORDED"
            row.paymentId shouldBe payment.id
            row.confirmedAt.shouldNotBeNull()
            shift(shift).expectedOf("PIX") shouldBe AMOUNT
            billing.balance(folio) shouldBe "-150.00"
            auditActions("billing.receipt-request.confirm", request) shouldBe 1L
            with(billing) {
                val read = call(GET, "/api/v1/folios/$folio/receipt-requests/$request", admin).expect(OK)
                read["status"].asString() shouldBe "RECORDED"
                read["paymentId"].asString() shouldBe payment.id.toString()
            }
        }

    @Test
    fun `a deposit confirmed by the polling job becomes one deposit payment`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier, deposit = true)
            charges.parkAllChecks()
            charges.stubPaid(txidOf(request))
            charges.dueAt(PaymentIntentId(intentOf(request)))

            job.run()

            awaitListener(intentOf(request)) shouldBe "COMPLETED"
            val payment = paymentsOf(folio).single()
            payment.deposit shouldBe true
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            receipt(request).status shouldBe "RECORDED"
            shift(shift).expectedOf("PIX") shouldBe AMOUNT
        }

    @Test
    fun `with the stored shift closed the payment goes to the open shift of the same operator`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val stored = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            closeShift(stored, cashier).status shouldBe OK
            val before = shift(stored)
            val current = billing.openShift(cashier.auth)

            confirmByWebhook(request, secret) shouldBe "COMPLETED"

            val payment = paymentsOf(folio).single()
            payment.shiftId shouldBe current
            payment.receivedBy shouldBe cashier.id
            receipt(request).status shouldBe "RECORDED"
            shift(current).expectedOf("PIX") shouldBe AMOUNT
            val after = shift(stored)
            after["status"].asString() shouldBe "CLOSED"
            after["expected"] shouldBe before["expected"]
            after["counts"] shouldBe before["counts"]
            after shouldBe before
        }

    @Test
    fun `a redelivered event never registers a second payment and never fails`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            confirmByWebhook(request, secret) shouldBe "COMPLETED"
            val event = eventOf(request)

            listener.on(event)
            listener.on(event)

            paymentsOfIntent(intentOf(request)) shouldBe 1L
            receipt(request).status shouldBe "RECORDED"
            auditActions("billing.receipt-request.confirm", request) shouldBe 1L
        }

    @Test
    fun `a folio intent without request and without payment still fails, and a manual one is ignored`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val manual =
                with(billing) {
                    pay(folio, cashier.auth, mapOf("method" to "PIX", "amount" to "80.00")).expect(CREATED)
                }
            val manualIntent = UUID.fromString(manual["paymentIntentId"].asString())
            val request = request(folio, cashier)
            val template = eventOf(request)

            listener.on(template.copy(intentId = manualIntent, amount = Money.of("80.00")))
            paymentsOfIntent(manualIntent) shouldBe 1L

            shouldThrow<IllegalStateException> { listener.on(template.copy(intentId = UuidV7.generate())) }
            paymentsOf(folio).size shouldBe 1
        }

    @Test
    fun `an event whose amount is not the request amount fails without recording anything`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)

            shouldThrow<IllegalStateException> { listener.on(eventOf(request, amount = "149.00")) }

            paymentsOf(folio).shouldBeEmpty()
            receipt(request).status shouldBe "AWAITING_PAYMENT"
            withClue("o evento certo depois registra") {
                listener.on(eventOf(request))
                paymentsOf(folio).size shouldBe 1
            }
        }

    @Test
    fun `a payment of the intent without the request recorded is an anomaly and nothing is marked`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            // Um pagamento da intenção gravado por fora (o pedido continua aguardando): o registro pelo evento não o
            // reconhece como seu.
            jdbc
                .sql(
                    """
                    INSERT INTO billing.payment (id, folio_id, payment_type, method, amount, deposit, payment_intent_id,
                        cashier_shift_id, business_date, received_at, received_by)
                    SELECT :id, :folio, 'PAYMENT', 'PIX', 150.00, false, :intent, :shift, s.opened_on, now(), :by
                    FROM billing.cashier_shift s WHERE s.id = :shift
                    """.trimIndent(),
                ).param("id", UuidV7.generate())
                .param("folio", folio)
                .param("intent", intentOf(request))
                .param("shift", shift)
                .param("by", cashier.id)
                .update() shouldBe 1

            shouldThrow<IllegalStateException> { listener.on(eventOf(request)) }

            receipt(request).status shouldBe "AWAITING_PAYMENT"
            paymentsOfIntent(intentOf(request)) shouldBe 1L
        }

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val CREATED = ReceiptRequestFixtures.CREATED
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
    }
}
