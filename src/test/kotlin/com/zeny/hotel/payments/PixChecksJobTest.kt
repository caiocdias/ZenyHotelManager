package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentConfirmations
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.application.PixCheckRun
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.PixChecksJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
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
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.Executor

/**
 * O job `payments-pix-checks` (D6 da E02 do M7): com o polling ligado e sem segredo de webhook, confirma a cobrança
 * paga no `FAKE_PSP`; com o polling desligado, só as avisadas e as vencidas; com mais cobranças devidas que o lote, as
 * mais atrasadas primeiro, e nenhuma fica sem vez; o aviso tardio fora da janela é limpo sem consulta. Fora de
 * transação, sob a trava `payments-pix-checks`, adiado nos testes. As cobranças de outros testes no banco compartilhado
 * ficam fora da vez ([PixChargeTestFixtures.parkAllChecks]).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do job, da verificação e do apoio
class PixChecksJobTest(
    @Autowired private val job: PixChecksJob,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val store: PixChargeStore,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val confirmations: PaymentConfirmations,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val providers: PaymentProviders,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val transactions: TransactionTemplate,
    @Value("\${zeny.payments.pix.checks.initial-delay}") private val initialDelay: Duration,
    @Autowired payments: PaymentsApi,
) : FakePspIntegrationTest() {
    // O mesmo contexto dos demais testes do webhook e da verificação.
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val charges = PixChargeTestFixtures(payments, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        charges.parkAllChecks()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `with polling on and no webhook secret the job confirms the charge paid at the provider`() {
        val charge = charges.sent()
        charges.stubPaid(charge.txid)
        clock.advance(Duration.ofSeconds(30))

        job.run()

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.SUCCEEDED
        charges.succeededPublications(charge.intentId) shouldBe 1
        charges.queries(charge.txid) shouldBe 1
        charges.checkRow(charge.intentId).checks shouldBe 1

        job.run()

        charges.queries(charge.txid) shouldBe 1
    }

    @Test
    fun `with polling off only the notified and the expired charges are checked`() {
        val quiet = charges.sent()
        val notified = charges.sent()
        val expired = charges.sent(Duration.ofMinutes(1))
        listOf(quiet, notified, expired).forEach { charges.stubActive(it.txid) }
        clock.advance(Duration.ofMinutes(4))
        charges.markRequested(notified.intentId)

        val run = checksWith(properties.pix.copy(pollingEnabled = false)).checkDue()

        run shouldBe PixCheckRun(checked = 2, expired = 1)
        charges.queries(quiet.txid) shouldBe 0
        charges.queries(notified.txid) shouldBe 1
        charges.queries(expired.txid) shouldBe 1
        charges.status(expired.intentId) shouldBe PaymentIntentStatus.EXPIRED
        charges.checkRow(notified.intentId).requestedAt shouldBe null
    }

    @Test
    fun `with more due charges than the batch the most overdue go first and none is left without a turn`() {
        val sent = List(3) { charges.sent() }
        sent.forEach { charges.stubActive(it.txid) }
        val now = charges.now()
        // O mais atrasado é o último criado.
        sent.forEachIndexed { index, charge -> charges.dueAt(charge.intentId, now - Duration.ofMinutes(index + 1L)) }
        val batchOfTwo = checksWith(properties.pix.copy(checks = PaymentsProperties.Checks(batchSize = 2)))

        batchOfTwo.checkDue() shouldBe PixCheckRun(checked = 2)

        sent.map { charges.queries(it.txid) } shouldBe listOf(0, 1, 1)

        batchOfTwo.checkDue() shouldBe PixCheckRun(checked = 1)

        sent.map { charges.queries(it.txid) } shouldBe listOf(1, 1, 1)
        sent.forEach { withClue(it.intentId) { charges.checkRow(it.intentId).nextCheckAt shouldBe now + THIRTY_S } }
    }

    @Test
    fun `the floor of the cadence comes from min-check-delay, for a provider confirmed only by polling`() {
        val charge = charges.sent()
        charges.stubActive(charge.txid)
        val now = charges.now()
        charges.dueAt(charge.intentId, now)
        val tenSeconds = Duration.ofSeconds(10)

        checksWith(properties.pix.copy(minCheckDelay = tenSeconds)).checkDue()

        charges.queries(charge.txid) shouldBe 1
        charges.checkRow(charge.intentId).nextCheckAt shouldBe now + tenSeconds
        properties.pix.minCheckDelay shouldBe THIRTY_S
        shouldThrow<IllegalArgumentException> { PaymentsProperties.Pix(minCheckDelay = Duration.ofSeconds(4)) }
        shouldThrow<IllegalArgumentException> { PaymentsProperties.Pix(minCheckDelay = Duration.ofMinutes(6)) }
    }

    @Test
    fun `a late notice outside the window is cleared by the job without a query`() {
        val charge = charges.sent(Duration.ofMinutes(1))
        charges.stubActive(charge.txid)
        clock.advance(Duration.ofMinutes(4))
        job.run()
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        FakePspServed.clear()
        clock.advance(properties.pix.lateNoticeWindow + Duration.ofSeconds(1))
        charges.stubPaid(charge.txid)
        charges.markRequested(charge.intentId)

        job.run()

        charges.queries(charge.txid) shouldBe 0
        charges.checkRow(charge.intentId).requestedAt shouldBe null
        charges.discrepancyKinds(charge.intentId) shouldBe emptyList()
    }

    @Test
    fun `a pending charge held by a discrepancy is recorded once and leaves the automatic checks without expiring`() {
        val charge = charges.sent(Duration.ofMinutes(5))
        charges.stubPaid(charge.txid, paidAmount = "149.99")
        clock.advance(Duration.ofSeconds(30))

        job.run()

        charges.discrepancyKinds(charge.intentId) shouldBe listOf("AMOUNT_MISMATCH")
        charges.queries(charge.txid) shouldBe 1

        // Muito depois da validade e da margem, com o aviso do webhook: nem consulta, nem vence, nem grava de novo.
        clock.advance(Duration.ofHours(1))
        charges.markRequested(charge.intentId)
        job.run()
        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        charges.queries(charge.txid) shouldBe 1
        charges.discrepancyKinds(charge.intentId) shouldBe listOf("AMOUNT_MISMATCH")
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.checkRow(charge.intentId).requestedAt shouldBe null
        discrepancyTrail(charge.intentId) shouldBe 1
    }

    @Test
    fun `a check row without a charge request is postponed instead of taking the batch forever`() {
        val intent = PaymentIntentFixtures(intents, transactions, jdbc).pending("10.00")
        jdbc
            .sql("INSERT INTO payments.pix_charge_check (intent_id, next_check_at, checks) VALUES (:id, :at, 0)")
            .param("id", intent.id.value)
            .param("at", java.sql.Timestamp.from(charges.now()))
            .update()

        job.run()

        charges.checkRow(intent.id).nextCheckAt shouldBe charges.now() + Duration.ofMinutes(30)
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `the job is scheduled by the pix properties, locked by name and deferred in tests`() {
        val method = PixChecksJob::class.java.getMethod("run")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.payments.pix.checks.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.payments.pix.checks.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "payments-pix-checks"
        lock.name shouldBe PixChecksJob.LOCK_NAME
        lock.lockAtMostFor shouldBe "PT30M"
        initialDelay shouldBe Duration.ofHours(24)
        properties.pix.pollingEnabled shouldBe true
        properties.pix.expiryGrace shouldBe Duration.ofMinutes(2)
        properties.pix.checks.batchSize shouldBe 50
    }

    /** Quantas divergências da intenção foram à trilha (o retrato leva o id dela). */
    private fun discrepancyTrail(id: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE entity_type = 'payments.confirmation-discrepancy' " +
                    "AND CAST(after_state AS text) LIKE :intent",
            ).param("intent", "%${id.value}%")
            .query(Int::class.java)
            .single()

    /** A verificação com os beans do contexto e os parâmetros [pix] no lugar dos configurados. */
    private fun checksWith(pix: PaymentsProperties.Pix) =
        PixChargeChecks(
            intents,
            store,
            discrepancies,
            confirmations,
            expirations,
            providers,
            properties.copy(pix = pix),
            clock,
            transactionManager,
        )

    private companion object {
        val THIRTY_S: Duration = Duration.ofSeconds(30)
    }
}
