package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundCheckRun
import com.zeny.hotel.payments.application.RefundCheckStore
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundRecord
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.RefundChecksJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

/**
 * O job `payments-refund-checks` (D5 da E16 do M7) contra o `FAKE_PSP`: `DEVOLVIDO` confirma, `NAO_REALIZADO` recusa
 * com `PROVIDER_NOT_DONE` e devolve o valor, `EM_PROCESSAMENTO` deixa a devolução pedida e a cadência anda; com mais
 * devoluções devidas que o lote, as mais atrasadas primeiro e nenhuma fica sem vez; uma exceção numa não para as
 * outras. Sob a trava `payments-refund-checks`, adiado nos testes.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do job, da verificação e do apoio
class RefundChecksJobTest(
    @Autowired private val job: RefundChecksJob,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val store: RefundCheckStore,
    @Autowired private val refundStore: PaymentRefundStore,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val providers: PaymentProviders,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val payments: PaymentsApi,
    @Autowired transactions: TransactionTemplate,
    @Autowired events: RefundEvents,
    @Value("\${zeny.payments.refunds.checks.initial-delay}") private val initialDelay: Duration,
) : FakePspIntegrationTest() {
    private val fixtures = RefundCheckTestFixtures(payments, intents, transactions, jdbc, clock, events)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        fixtures.parkAllChecks()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `the job confirms a refund the provider says refunded, once`() {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "DEVOLVIDO")
        clock.advance(Duration.ofSeconds(30))

        job.run()

        fixtures.row(refund).status shouldBe PaymentRefundStatus.SUCCEEDED
        fixtures.refunded(refund) shouldBe 1
        fixtures.queries(refund) shouldBe 1
        fixtures.checkRow(refund).checks shouldBe 1

        job.run()

        fixtures.queries(refund) shouldBe 1
    }

    @Test
    fun `the job refuses a refund the provider did not do, with the code, the event and the amount back`() {
        val (intent, endToEndId) = fixtures.confirmedIntent("100.00")
        val refund = fixtures.requestedOf(intent, endToEndId, "100.00")
        FakePspTestServer.stubRefund(
            endToEndId,
            refund.reference,
            FakePspTestServer.refund(refund.reference, RefundCheckTestFixtures.RETURN_ID, "100.00", "EM_PROCESSAMENTO"),
        )
        payments.sendRefund(refund.id)
        fixtures.stubStatus(refund, "NAO_REALIZADO")
        clock.advance(Duration.ofSeconds(30))

        job.run()

        fixtures.row(refund) shouldBe RefundCheckTestFixtures.RefundRow(PaymentRefundStatus.FAILED, "PROVIDER_NOT_DONE")
        fixtures.failed(refund) shouldBe 1
        fixtures.refunded(refund) shouldBe 0
        payments
            .requestRefund(
                intent,
                com.zeny.hotel.shared.Money
                    .of("100.00"),
            ).status shouldBe
            RefundStatus.REQUESTED
    }

    @Test
    fun `a refund still processing stays requested and the cadence moves by the formula`() {
        val refund = fixtures.sent()
        fixtures.stubStatus(refund, "EM_PROCESSAMENTO")
        clock.advance(Duration.ofMinutes(10))

        job.run()

        fixtures.row(refund).status shouldBe PaymentRefundStatus.REQUESTED
        // Idade de 10 min: max(30 s, min(10 min / 10, 30 min)) = 1 min.
        fixtures.checkRow(refund) shouldBe
            RefundCheckTestFixtures.CheckRow(fixtures.now() + Duration.ofMinutes(1), 1)

        clock.advance(Duration.ofMinutes(5))
        job.run()

        fixtures.checkRow(refund).checks shouldBe 2
        // Idade de 15 min e 30 s... a cadência volta a partir de agora: 1 min 30 s.
        fixtures.checkRow(refund).nextCheckAt shouldBe fixtures.now() + Duration.ofSeconds(90)
    }

    @Test
    fun `with more due refunds than the batch the most overdue go first and none is left without a turn`() {
        val sent = List(3) { fixtures.sent() }
        sent.forEach { fixtures.stubStatus(it, "EM_PROCESSAMENTO") }
        val now = fixtures.now()
        // O mais atrasado é o último criado.
        sent.forEachIndexed { index, refund -> fixtures.dueAt(refund, now - Duration.ofMinutes(index + 1L)) }
        val batchOfTwo = checksWith(properties.refunds.copy(checks = PaymentsProperties.Checks(batchSize = 2)))

        batchOfTwo.checkDue() shouldBe RefundCheckRun(checked = 2)

        sent.map { fixtures.queries(it) } shouldBe listOf(0, 1, 1)

        batchOfTwo.checkDue() shouldBe RefundCheckRun(checked = 1)

        sent.map { fixtures.queries(it) } shouldBe listOf(1, 1, 1)
        sent.forEach { withClue(it.id) { fixtures.checkRow(it).nextCheckAt shouldBe now + Duration.ofSeconds(30) } }
    }

    @Test
    fun `an exception on one refund is postponed to the maximum and does not stop the others`() {
        val broken = fixtures.sent()
        val healthy = fixtures.sent()
        fixtures.stubStatus(healthy, "DEVOLVIDO")
        fixtures.dueAt(broken)
        fixtures.dueAt(healthy)
        val failing =
            object : RefundCheckStore by store {
                override fun find(refundId: UUID): RefundRecord? =
                    if (refundId == broken.id) error("falha de teste") else store.find(refundId)
            }

        val run = checksWith(properties.refunds, failing).checkDue()

        run shouldBe RefundCheckRun(checked = 2, confirmed = 1, errors = 1)
        fixtures.checkRow(broken).nextCheckAt shouldBe fixtures.now() + Duration.ofMinutes(30)
        fixtures.row(healthy).status shouldBe PaymentRefundStatus.SUCCEEDED
    }

    @Test
    fun `refunds in a final state and with the cadence in the future are not selected`() {
        val done = fixtures.sent()
        fixtures.stubStatus(done, "DEVOLVIDO")
        val future = fixtures.sent()
        fixtures.stubStatus(future, "DEVOLVIDO")
        fixtures.dueAt(done)
        job.run()
        fixtures.refunded(done) shouldBe 1
        FakePspServed.clear()
        fixtures.dueAt(done)
        val checksBefore = fixtures.checkRow(done).checks

        job.run()

        fixtures.queries(done) shouldBe 0
        fixtures.queries(future) shouldBe 0
        store.due(fixtures.now(), 10) shouldBe emptyList()
        fixtures.checkRow(done).checks shouldBe checksBefore
        fixtures.checkRow(future).checks shouldBe 0
    }

    @Test
    fun `the job is scheduled by the refund properties, locked by name and deferred in tests`() {
        val method = RefundChecksJob::class.java.getMethod("run")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.payments.refunds.checks.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.payments.refunds.checks.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "payments-refund-checks"
        lock.name shouldBe RefundChecksJob.LOCK_NAME
        lock.lockAtMostFor shouldBe "PT30M"
        initialDelay shouldBe Duration.ofHours(24)
        properties.refunds.unsentTimeout shouldBe Duration.ofHours(24)
        properties.refunds.checks.batchSize shouldBe 50
    }

    /** A verificação com os beans do contexto e os parâmetros [refundProperties] no lugar dos configurados. */
    private fun checksWith(
        refundProperties: PaymentsProperties.Refunds,
        checkStore: RefundCheckStore = store,
    ) = RefundChecks(
        checkStore,
        intents,
        refundStore,
        refunds,
        providers,
        connections,
        properties.copy(refunds = refundProperties),
        clock,
        transactionManager,
    )
}
