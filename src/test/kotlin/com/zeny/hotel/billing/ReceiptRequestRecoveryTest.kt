package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.ReceiptRecoveries
import com.zeny.hotel.billing.application.ReceiptRecovery
import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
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
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Executor

/**
 * A intenção `SUCCEEDED` sem pagamento na conta (M7 E34, D11 da E05): o `PaymentSucceeded` abandonado no outbox ou
 * recusado pelo `billing` deixa o pedido `AWAITING_PAYMENT` com a intenção paga. A busca ([ReceiptRecoveries]) o acha e
 * o registra uma única vez pelo mesmo caminho do evento (turno da H4 ou "a alocar"), com a trilha
 * `billing.receipt-request.recover`; a recusa do `billing` (valor diferente, pagamento já existente) é apontada a quem
 * revisa os turnos, uma vez, sem lançar. O evento abandonado é simulado pela intenção paga direto no banco (sem
 * publicação). No mesmo contexto dos testes do registro pelo evento.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestRecoveryTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val recoveries: ReceiptRecoveries,
    @Autowired private val service: ReceiptRequestService,
    @Autowired private val payments: PaymentsApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a paid intent whose event never arrived is recorded once in the stored shift, with its own trail`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            paidWithoutEvent(request)

            recoveries.run()

            val payment = paymentsOf(folio).single()
            payment.method shouldBe "PIX"
            payment.amount shouldBe AMOUNT
            payment.shiftId shouldBe shift
            payment.receivedBy shouldBe cashier.id
            payment.intentId shouldBe intentOf(request)
            val row = receipt(request)
            row.status shouldBe "RECORDED"
            row.paymentId shouldBe payment.id
            row.confirmedAt.shouldNotBeNull()
            billing.balance(folio) shouldBe "-150.00"
            auditActions("billing.receipt-request.recover", request) shouldBe 1L
            auditActions("billing.receipt-request.confirm", request) shouldBe 0L

            // O evento que chega atrasado e uma nova busca não registram outra vez.
            listener.on(eventOf(request))
            recoveries.run()
            paymentsOfIntent(intentOf(request)) shouldBe 1L
            auditActions("billing.receipt-request.recover", request) shouldBe 1L
        }

    @Test
    fun `without an open shift of whom asked the paid intent becomes unallocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            closeShift(shift, cashier).status shouldBe OK
            paidWithoutEvent(request)

            recoveries.run()

            paymentsOf(folio).shouldBeEmpty()
            receipt(request).status shouldBe "UNALLOCATED"
            receipt(request).confirmedAt.shouldNotBeNull()
            auditActions("billing.receipt-request.recover", request) shouldBe 1L
        }

    @Test
    fun `a pending intent, a recently paid one and one already recorded by the event are left alone`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val pending = request(folio, cashier)
            val recent = request(folio, cashier)
            paidWithoutEvent(recent, minutesAgo = 1)
            val byEvent = request(folio, cashier)
            paidWithoutEvent(byEvent)
            listener.on(eventOf(byEvent))

            recoveries.run()

            receipt(pending).status shouldBe "AWAITING_PAYMENT"
            receipt(recent).status shouldBe "AWAITING_PAYMENT"
            receipt(byEvent).status shouldBe "RECORDED"
            paymentsOf(folio).size shouldBe 1
            listOf(pending, recent, byEvent).forEach {
                auditActions("billing.receipt-request.recover", it) shouldBe 0L
            }
        }

    @Test
    fun `an intent paid with another amount is refused without posting`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            paidWithoutEvent(request)
            // O valor da intenção não muda no banco (gatilho de coluna fixa): a intenção lida com outro valor.
            val intent = PaymentIntentId(intentOf(request))
            val paid = payments.intents(listOf(intent)).getValue(intent)

            service.recover(paid.copy(amount = Money.of("149.00"))) shouldBe ReceiptRecovery.AMOUNT_MISMATCH

            paymentsOf(folio).shouldBeEmpty()
            receipt(request).status shouldBe "AWAITING_PAYMENT"
            auditActions("billing.receipt-request.recover", request) shouldBe 0L
            withClue("o valor certo depois registra") {
                service.recover(paid) shouldBe ReceiptRecovery.RECORDED
                paymentsOf(folio).size shouldBe 1
            }
        }

    @Test
    fun `an intent that already has a payment is refused without posting and pointed out once`(): Unit =
        with(receipts) {
            val reviewer = reviewer()
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            paidWithoutEvent(request)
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

            recoveries.run()

            receipt(request).status shouldBe "AWAITING_PAYMENT"
            paymentsOfIntent(intentOf(request)) shouldBe 1L
            auditActions("billing.receipt-request.recover", request) shouldBe 0L
            val alerts = alertsOf(reviewer)
            alerts.shouldNotBeEmpty()
            alerts.forEach { it shouldNotContain request.toString() }

            recoveries.run()

            alertsOf(reviewer) shouldBe alerts
            receipt(request).status shouldBe "AWAITING_PAYMENT"
        }

    /**
     * A intenção do pedido [request] paga há [minutesAgo] minutos, pelo relógio da aplicação (o mesmo do corte da
     * busca; o `MutableClock` do contexto não anda sozinho), sem o `PaymentSucceeded` publicado (o evento
     * abandonado).
     */
    private fun paidWithoutEvent(
        request: UUID,
        minutesAgo: Long = 60,
    ) {
        jdbc
            .sql(
                """
                UPDATE payments.payment_intent
                SET status = 'SUCCEEDED',
                    succeeded_at = :succeededAt, end_to_end_id = :e2e
                WHERE id = :id AND status = 'PENDING'
                """.trimIndent(),
            ).param("succeededAt", (clock.instant() - Duration.ofMinutes(minutesAgo)).atOffset(ZoneOffset.UTC))
            .param(
                "e2e",
                E2E_PREFIX +
                    UuidV7
                        .generate()
                        .toString()
                        .replace("-", "")
                        .takeLast(E2E_TAIL),
            ).param("id", receipts.intentOf(request))
            .update() shouldBe 1
    }

    private fun reviewer(): TestUser = iam.createUserWith(TestGrant(definition(BillingPermissions.SHIFTS_REVIEW), ALL))

    /** Os textos dos alertas de falha de integração do [user], na ordem de criação. */
    private fun alertsOf(user: TestUser): List<String> =
        jdbc
            .sql(
                "SELECT title || ' ' || body FROM notifications.notification " +
                    "WHERE type = 'notifications.integration-failure' AND recipient_id = :user ORDER BY id",
            ).param("user", user.id.value)
            .query { rs, _ -> rs.getString(1) }
            .list()

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
        const val E2E_PREFIX = "E12345678202612041000"
        const val E2E_TAIL = 11
    }
}
