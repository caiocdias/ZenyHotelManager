package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundCheck
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundCheckStore
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundOutcome
import com.zeny.hotel.payments.application.UnsentProof
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * Correções da revisão final da E16 do M7: a prova do `404` exige a conexão vigente no ambiente da marca, sob a trava
 * do pedido; a linha de cadência cuja devolução não pode ser consultada é adiada, e não volta a cada minuto; a consulta
 * leva o id do pedido como referência de correlação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do apoio
class RefundChecksReviewFixesTest(
    @Autowired private val checks: RefundChecks,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val checkStore: RefundCheckStore,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired intents: PaymentIntentStore,
    @Autowired events: RefundEvents,
) : FakePspIntegrationTest() {
    private val fixtures = RefundCheckTestFixtures(payments, intents, transactions, jdbc, clock, events)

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
    fun `the 404 proof is refused when the provider has no connection under the request lock`() {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund, "HOMOLOGATION")
        fixtures.disconnect()

        refunds.failUnsent(
            refund.id,
            "REQUEST_DISMISSED",
            UnsentProof.NotFound(fixtures.requestId(refund), PaymentProviderEnvironment.HOMOLOGATION),
        ) shouldBe RefundOutcome.Unchanged(PaymentRefundStatus.REQUESTED)

        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.failed(refund) shouldBe 0
    }

    @Test
    fun `a cadence row without the request to the provider is postponed to the maximum`() {
        val (intent, _) = fixtures.confirmedIntent()
        val refund =
            checkNotNull(
                transactions.execute {
                    val created = refunds.request(intent, Money.of("10.00"))
                    checkStore.add(RefundCheck(created.id, fixtures.now(), 0))
                    created.id
                },
            )

        checks.check(refund) shouldBe RefundCheckOutcome.NotApplicable

        val row =
            jdbc
                .sql("SELECT next_check_at, checks FROM payments.refund_check WHERE refund_id = :id")
                .param("id", refund)
                .query { rs, _ -> rs.getTimestamp(1).toInstant() to rs.getInt(2) }
                .single()
        row shouldBe (fixtures.now() + Duration.ofMinutes(30) to 1)
    }

    @Test
    fun `the query carries the request id as the correlation reference`() {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "EM_PROCESSAMENTO")
        val before = callsOf(fixtures.requestId(refund).toString())

        checks.check(refund.id) shouldBe RefundCheckOutcome.StillProcessing

        callsOf(fixtures.requestId(refund).toString()) shouldBe before + 1
        callsOf(refund.id.toString()) shouldBe 0
    }

    private fun callsOf(correlation: String): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.integration_call WHERE correlation_ref = :ref")
            .param("ref", correlation)
            .query(Int::class.java)
            .single()
}
