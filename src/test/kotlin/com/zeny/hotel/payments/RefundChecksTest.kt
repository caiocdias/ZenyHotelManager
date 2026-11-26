package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundOutcome
import com.zeny.hotel.payments.application.UnsentProof
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * A verificação de uma devolução pela consulta ao provedor (D4 da E16 do M7) contra o `FAKE_PSP` no WireMock: o que
 * cada situação do pedido ao provedor faz (consulta, espera ou recusa sem consulta, com a prova), a resposta que não
 * casa com a devolução, e a recusa da devolução nunca enviada com uma só entrada de trilha. Fora de transação.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por caminho
class RefundChecksTest(
    @Autowired private val checks: RefundChecks,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired intents: PaymentIntentStore,
    @Autowired events: RefundEvents,
) : FakePspIntegrationTest() {
    private val fixtures = RefundCheckTestFixtures(payments, intents, transactions, jdbc, clock, events)
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)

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
    fun `a sent refund the provider says refunded is confirmed once`() {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "DEVOLVIDO")

        checks.check(refund.id) shouldBe RefundCheckOutcome.Confirmed

        fixtures.row(refund).status shouldBe PaymentRefundStatus.SUCCEEDED
        fixtures.refunded(refund) shouldBe 1
        fixtures.queries(refund) shouldBe 1
        checks.check(refund.id) shouldBe RefundCheckOutcome.NotApplicable
        fixtures.queries(refund) shouldBe 1
    }

    @Test
    fun `a request that failed locally or is queued with a connection is not queried and the refund stays requested`() {
        val failed = fixtures.requested()
        fixtures.failRequest(failed)
        val queued = fixtures.requested()
        fixtures.stubStatus(failed, "DEVOLVIDO")
        fixtures.stubStatus(queued, "DEVOLVIDO")

        checks.check(failed.id) shouldBe RefundCheckOutcome.NotApplicable
        checks.check(queued.id) shouldBe RefundCheckOutcome.NotApplicable

        FakePspServed.total() shouldBe 0
        fixtures.row(failed).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.row(queued).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.checkRow(failed).checks shouldBe 1
        fixtures.checkRow(queued).checks shouldBe 1
    }

    @Test
    fun `a never sent refund without a connection is refused after the timeout and the late send is invalid`() {
        val refund = fixtures.requested()
        fixtures.disconnect()

        checks.check(refund.id) shouldBe RefundCheckOutcome.NotApplicable
        clock.advance(Duration.ofHours(23))
        checks.check(refund.id) shouldBe RefundCheckOutcome.NotApplicable
        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED

        clock.advance(Duration.ofHours(1) + Duration.ofSeconds(1))
        checks.check(refund.id) shouldBe RefundCheckOutcome.Failed

        fixtures.row(refund) shouldBe RefundCheckTestFixtures.RefundRow(PaymentRefundStatus.FAILED, "REQUEST_NOT_SENT")
        fixtures.failed(refund) shouldBe 1
        trails.trail(FAIL_UNSENT, refund.id) shouldHaveSize 1
        trails.trail(FAIL, refund.id) shouldHaveSize 0
        FakePspServed.total() shouldBe 0

        // O provedor volta: o envio toma o pedido, e ele cai em REQUEST_INVALID, sem PUT.
        iam.enableFakePsp()
        payments.sendRefund(refund.id).requestStatus shouldBe RefundRequestStatus.FAILED
        fixtures.requestRow(refund).lastFailure shouldBe "REQUEST_INVALID"
        fixtures.writes(refund) shouldBe 0
    }

    @Test
    fun `a never sent refund with the write mark is not refused nor queried without a connection`() {
        val refund = fixtures.requested()
        fixtures.markRequest(refund)
        fixtures.disconnect()
        clock.advance(Duration.ofDays(2))

        checks.check(refund.id) shouldBe RefundCheckOutcome.NotApplicable

        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `a dismissed request without the mark refuses the refund with REQUEST_DISMISSED, with no query`() {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund)
        fixtures.stubStatus(refund, "DEVOLVIDO")

        checks.check(refund.id) shouldBe RefundCheckOutcome.Failed

        fixtures.row(refund) shouldBe RefundCheckTestFixtures.RefundRow(PaymentRefundStatus.FAILED, "REQUEST_DISMISSED")
        fixtures.failed(refund) shouldBe 1
        fixtures.queries(refund) shouldBe 0
        trails.trail(FAIL_UNSENT, refund.id) shouldHaveSize 1
    }

    @Test
    fun `a dismissed request with the mark is queried, and a 404 refuses the refund, with no body in the log`(
        output: CapturedOutput,
    ) {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund, "HOMOLOGATION")
        FakePspServed.stub("GET", refund.path, NOT_FOUND, """{"title":"Marcador-404-7743"}""")

        checks.check(refund.id) shouldBe RefundCheckOutcome.Failed

        fixtures.queries(refund) shouldBe 1
        fixtures.row(refund) shouldBe RefundCheckTestFixtures.RefundRow(PaymentRefundStatus.FAILED, "REQUEST_DISMISSED")
        fixtures.failed(refund) shouldBe 1
        output.all shouldNotContain "Marcador-404-7743"
    }

    @Test
    fun `a refund that becomes final between the query and the apply yields a discrepancy, not an error`() {
        val refund = fixtures.sent()
        val body =
            FakePspTestServer.refund(refund.reference, RefundCheckTestFixtures.RETURN_ID, refund.amount, "DEVOLVIDO")
        FakePspServed.stub("GET", refund.path, 200, body, delayMs = 3000)
        val pool =
            java.util.concurrent.Executors
                .newSingleThreadExecutor()
        try {
            val running = pool.submit<RefundCheckOutcome> { checks.check(refund.id) }
            // A consulta chegou ao WireMock (e está presa no atraso dele): a leitura já viu a devolução REQUESTED.
            org.awaitility.Awaitility
                .await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted {
                    FakePspTestServer.server.verify(
                        1,
                        com.github.tomakehurst.wiremock.client.WireMock
                            .getRequestedFor(
                                com.github.tomakehurst.wiremock.client.WireMock
                                    .urlEqualTo(refund.path),
                            ),
                    )
                }
            refunds.fail(refund.id, "OPERATOR_TEST", fixtures.now())

            running.get(20, java.util.concurrent.TimeUnit.SECONDS) shouldBe
                RefundCheckOutcome.Discrepancy(ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)
        } finally {
            pool.shutdownNow()
        }

        fixtures.row(refund).status shouldBe PaymentRefundStatus.FAILED
        fixtures.refunded(refund) shouldBe 0
        jdbc
            .sql("SELECT count(*) FROM payments.confirmation_discrepancy WHERE refund_id = :id")
            .param("id", refund.id)
            .query(Int::class.java)
            .single() shouldBe 1
    }

    @Test
    fun `a dismissed request with the mark and a refund found at the provider applies it`() {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund, "HOMOLOGATION")
        fixtures.stubStatus(refund, "DEVOLVIDO")

        checks.check(refund.id) shouldBe RefundCheckOutcome.Confirmed

        fixtures.row(refund).status shouldBe PaymentRefundStatus.SUCCEEDED
        fixtures.refunded(refund) shouldBe 1
    }

    @Test
    fun `a dismissed request with the mark and another failure waits`() {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund, "HOMOLOGATION")
        FakePspServed.stub("GET", refund.path, SERVER_ERROR, "{}")

        checks.check(refund.id) shouldBe RefundCheckOutcome.QueryFailed(ProviderFailure.SERVER_ERROR)

        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.checkRow(refund).checks shouldBe 1
    }

    @Test
    fun `a dismissed request with the mark of another environment is neither queried nor refused`() {
        val refund = fixtures.requested()
        fixtures.dismissRequest(refund, "PRODUCTION")
        FakePspServed.stub("GET", refund.path, NOT_FOUND, "{}")

        checks.check(refund.id) shouldBe RefundCheckOutcome.NotApplicable

        FakePspServed.total() shouldBe 0
        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
    }

    @Test
    fun `NotDone refuses with PROVIDER_NOT_DONE and frees the amount, with no provider text in the log`(
        output: CapturedOutput,
    ) {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "NAO_REALIZADO", extra = ""","motivo":"Marcador-Motivo-5521"""")

        checks.check(refund.id) shouldBe RefundCheckOutcome.Failed

        fixtures.row(refund) shouldBe RefundCheckTestFixtures.RefundRow(PaymentRefundStatus.FAILED, "PROVIDER_NOT_DONE")
        fixtures.failed(refund) shouldBe 1
        output.all shouldNotContain "Marcador-Motivo-5521"
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE entity_id = :id AND " +
                    "(CAST(before_state AS text) LIKE '%Marcador-Motivo-5521%' OR " +
                    "CAST(after_state AS text) LIKE '%Marcador-Motivo-5521%')",
            ).param("id", refund.id.toString())
            .query(Int::class.java)
            .single() shouldBe 0
    }

    @Test
    fun `processing keeps the refund requested`() {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "EM_PROCESSAMENTO")

        checks.check(refund.id) shouldBe RefundCheckOutcome.StillProcessing

        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.checkRow(refund) shouldBe
            RefundCheckTestFixtures.CheckRow(fixtures.now() + Duration.ofSeconds(30), 1)
    }

    @Test
    fun `a response that does not match the refund is a failed query, applies nothing and logs no body`(
        output: CapturedOutput,
    ) {
        val refund = fixtures.sent()
        val other = "abcdefghijklmnopqrstuvwxyzabcdef"
        val badReturn = "D1234-Marcador-Corpo-9981"
        val cases =
            listOf(
                { fixtures.stubStatus(refund, "DEVOLVIDO", refundId = other) },
                { fixtures.stubStatus(refund, "DEVOLVIDO", amount = "149.99") },
                { fixtures.stubStatus(refund, "ESTRANHO", extra = ""","motivo":"Marcador-Corpo-9981"""") },
                { fixtures.stubStatus(refund, "DEVOLVIDO", returnId = badReturn) },
            )

        cases.forEach { stub ->
            stub()
            checks.check(refund.id) shouldBe RefundCheckOutcome.QueryFailed(ProviderFailure.UNKNOWN_OUTCOME)
            fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        }

        fixtures.refunded(refund) shouldBe 0
        fixtures.failed(refund) shouldBe 0
        fixtures.checkRow(refund).checks shouldBe cases.size
        output.all shouldNotContain "Marcador-Corpo-9981"
        output.all shouldNotContain "Marcador-Motivo-5521"
    }

    @Test
    fun `failUnsent refuses a proof that does not hold, leaving the refund requested`() {
        val marked = fixtures.requested()
        fixtures.markRequest(marked)
        val sent = fixtures.sent()
        val requestOfMarked = fixtures.requestId(marked)

        refunds.failUnsent(marked.id, "REQUEST_NOT_SENT", UnsentProof.NoMark(requestOfMarked)) shouldBe
            RefundOutcome.Unchanged(PaymentRefundStatus.REQUESTED)
        refunds.failUnsent(sent.id, "REQUEST_NOT_SENT", UnsentProof.NoMark(fixtures.requestId(sent))) shouldBe
            RefundOutcome.Unchanged(PaymentRefundStatus.REQUESTED)
        refunds.failUnsent(
            marked.id,
            "REQUEST_DISMISSED",
            UnsentProof.NotFound(requestOfMarked, PaymentProviderEnvironment.HOMOLOGATION),
        ) shouldBe RefundOutcome.Unchanged(PaymentRefundStatus.REQUESTED)

        fixtures.row(marked).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.row(sent).status shouldBe PaymentRefundStatus.REQUESTED
        trails.trail(FAIL_UNSENT, marked.id) shouldHaveSize 0
    }

    @Test
    fun `an unknown refund is not applicable and a check inside a transaction is refused`() {
        checks.check(java.util.UUID.randomUUID()) shouldBe RefundCheckOutcome.NotApplicable
        val refund = fixtures.sent()

        shouldThrow<IllegalStateException> { transactions.execute { checks.check(refund.id) } }
        shouldThrow<IllegalStateException> { transactions.execute { checks.checkDue() } }

        FakePspServed.total() shouldBe 0
    }

    private companion object {
        const val FAIL = "payments.refund.fail"
        const val FAIL_UNSENT = "payments.refund.fail-unsent"
        const val NOT_FOUND = 404
        const val SERVER_ERROR = 500
    }
}
