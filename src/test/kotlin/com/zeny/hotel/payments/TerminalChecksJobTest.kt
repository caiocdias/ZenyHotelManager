package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.Instant

/**
 * O job `payments-terminal-checks` (D5 e D8 da E18 do M7) contra o `FAKE_PSP` no WireMock: confirma a operação aprovada
 * pela consulta (a venda na `card_transaction` como `RECORDED`, `SMART_POS`, `PROVIDER`, com o apelido, a bandeira e os
 * 4 últimos, sem NSU; a intenção `SUCCEEDED` com o instante limitado a `[criação, agora]`; um `PaymentSucceeded`), e a
 * verificação repetida não grava nada de novo. O PAN de teste da resposta não chega à tabela, ao registro de
 * integração nem à trilha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
class TerminalChecksJobTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val job: TerminalChecksJob,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = TerminalCheckTestSupport(payments, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `the job confirms an approved operation and records the sale from the provider`() {
        val sent = support.sent()
        val paymentId = TerminalCheckTestSupport.newPaymentId()
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(paymentId, approvedAt = "2000-01-01T00:00:00Z")),
        )
        support.parkOthers(sent.intentId)
        support.dueNow(sent.intentId)

        job.run()

        val intent = support.intent(sent.intentId)
        intent.status shouldBe PaymentIntentStatus.SUCCEEDED
        // O instante do provedor vem antes da intenção: limitado à criação dela.
        intent.succeededAt shouldBe intent.createdAt
        intent.providerReference shouldBe sent.reference
        val sale = support.cardTransactions(sent.intentId).single()
        sale.mode shouldBe CardMode.SMART_POS
        sale.kind shouldBe CardTransactionKind.SALE
        sale.source shouldBe CardTransactionSource.PROVIDER
        sale.terminalId shouldBe TerminalOperationTestSupport.ALIAS
        sale.acquirer shouldBe "FAKE_PSP"
        sale.providerPaymentId shouldBe paymentId
        sale.nsu.shouldBeNull()
        sale.brand shouldBe "MASTER"
        sale.last4 shouldBe "4321"
        sale.authorizationCode shouldBe "A1B2C3"
        sale.amount shouldBe intent.amount
        sale.result shouldBe CardResult.APPROVED
        sale.outcome shouldBe CardReportOutcome.RECORDED
        support.publications(sent.intentId) shouldBe 1
        support.row(sent.intentId).lastState shouldBe "APPROVED"
        support.row(sent.intentId).lastFinal shouldBe true
        support.queries(sent.orderId) shouldBe 1

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.AlreadyConfirmed

        support.cardTransactions(sent.intentId) shouldHaveSize 1
        support.publications(sent.intentId) shouldBe 1
    }

    @Test
    fun `the confirmation instant is the approval of the provider bounded by now`() {
        val sent = support.sent()
        val future = Instant.parse("2999-01-01T00:00:00Z")
        support.stubOrder(
            sent.orderId,
            order(sent.orderId, sent.reference, "processed", payment(approvedAt = "$future")),
        )

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed

        val intent = support.intent(sent.intentId)
        val succeededAt = intent.succeededAt.shouldNotBeNull()
        succeededAt shouldBeGreaterThanOrEqualTo intent.createdAt
        succeededAt shouldBeLessThanOrEqualTo support.now()
    }

    @Test
    fun `the card digits of the answer reach neither the sale, the integration record nor the trail`() {
        val sent = support.sent()
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))

        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed

        listOf("payments.card_transaction", "payments.integration_call", "audit.audit_entry").forEach {
            support.rowsWithTestPan(it) shouldBe 0
        }
        TEST_PAN.length shouldBe 16
    }

    @Test
    fun `the job is scheduled under its own ShedLock lock of up to ten minutes`() {
        val method = TerminalChecksJob::class.java.getMethod("run")
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()

        lock.name shouldBe "payments-terminal-checks"
        TerminalChecksJob.LOCK_NAME shouldBe "payments-terminal-checks"
        Duration.parse(lock.lockAtMostFor) shouldBe Duration.ofMinutes(10)
    }
}
