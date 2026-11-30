package com.zeny.hotel.billing

import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.LimitValue
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
import java.util.concurrent.Executor

/**
 * Ataque do testador à autorização do estorno Smart POS pela conta (E24 do M7, RN-12): a aprovação dada para outro
 * recebimento não serve; o aprovador sem `billing.payments.refund` não aprova; o solicitante não aprova a si mesmo; o
 * valor a um centavo do recebimento é recusado antes da aprovação. Em todos, nada chega ao adquirente.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class CardRefundRequestAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired job: TerminalChecksJob,
    @Autowired mockMvc: MockMvc,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired jsonMapper: JsonMapper,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val smartPos = SmartPosReceiptFixtures(receipts, jdbc)
    private val sales = SmartPosRefundFixtures(receipts, smartPos, job, jdbc)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val billing get() = refunds.billing
    private val total = ReceiptRequestFixtures.AMOUNT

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

    @Test
    fun `an approval given for another Smart POS receipt does not authorize this refund`() {
        val first = sales.paid()
        val second = sales.paid()
        sales.stubRefund(first, 201, sales.refundedOrder(first))
        sales.stubRefund(second, 201, sales.refundedOrder(second))
        val clerk = refunds.clerk()
        val required =
            with(billing) {
                refunds.request(first.folio, first.payment, total, clerk.auth).problem(403, "APPROVAL_REQUIRED")
            }
        val approval = with(billing) { refunds.approve(clerk, required, refunds.approver()).expect(201) }

        val misused =
            refunds.request(second.folio, second.payment, total, clerk.auth, approval["approvalToken"].asString())

        withClue(misused.getContentAsString(Charsets.UTF_8)) { misused.status shouldBe 403 }
        refunds.requestRows(second.folio) shouldBe 0L
        sales.refundPosts(second) shouldBe 0
        sales.refundPosts(first) shouldBe 0
    }

    @Test
    fun `an approver without the refund permission cannot approve the Smart POS refund`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val clerk = refunds.clerk()
        val required =
            with(billing) {
                refunds.request(paid.folio, paid.payment, total, clerk.auth).problem(403, "APPROVAL_REQUIRED")
            }
        val powerless = iam.createUserWith(TestGrant(definition(BillingPermissions.FOLIOS_READ), ALL))
        val pin = "4826"
        iam.setPin(powerless, pin)

        val refused = refunds.approve(clerk, required, RefundRequestFixtures.Approver(powerless, pin))

        withClue(refused.getContentAsString(Charsets.UTF_8)) { refused.status shouldNotBe 201 }
        refunds.requestRows(paid.folio) shouldBe 0L
        sales.refundPosts(paid) shouldBe 0
    }

    @Test
    fun `the requester cannot approve their own Smart POS refund`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val limited =
            RefundRequestFixtures
                .Requester(
                    iam.createUserWith(
                        TestGrant(definition(BillingPermissions.FOLIOS_READ), ALL),
                        TestGrant(definition(BillingPermissions.CASHIER_OPERATE), ALL),
                        TestGrant(
                            definition(BillingPermissions.PAYMENTS_REFUND),
                            ALL,
                            mapOf(BillingPermissions.MAX_AMOUNT to LimitValue.Max(Money.of("1.00").amount)),
                        ),
                    ),
                ).also { billing.openShift(it.auth) }
        val pin = "5917"
        iam.setPin(limited.user, pin)
        val required =
            with(billing) {
                refunds.request(paid.folio, paid.payment, total, limited.auth).problem(403, "APPROVAL_REQUIRED")
            }

        val self = refunds.approve(limited, required, RefundRequestFixtures.Approver(limited.user, pin))

        withClue(self.getContentAsString(Charsets.UTF_8)) { self.status shouldNotBe 201 }
        refunds.requestRows(paid.folio) shouldBe 0L
        sales.refundPosts(paid) shouldBe 0
    }

    @Test
    fun `one cent above or below the Smart POS receipt is refused before the approval without writing`() {
        val paid = sales.paid()
        sales.stubRefund(paid, 201, sales.refundedOrder(paid))
        val manager = refunds.manager()
        val cent = Money.of("0.01")

        listOf(Money.of(total) - cent, Money.of(total) + cent).forEach { amount ->
            withClue(amount) {
                with(billing) {
                    refunds
                        .request(paid.folio, paid.payment, amount.amount.toPlainString(), manager.auth)
                        .problem(422, "REFUND_PARTIAL_NOT_SUPPORTED")
                }
            }
        }
        refunds.requestRows(paid.folio) shouldBe 0L
        sales.refundPosts(paid) shouldBe 0
    }
}
