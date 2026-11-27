package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.reset
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * O job `payments-tef-expiry` (D3 da E03 do M7): a intenção TEF vencida expira sem consulta a ninguém (o TEF não tem
 * provedor a consultar), a que não venceu segue `PENDING`, uma exceção numa não para as outras, e só o TEF é visto.
 * Sob a trava `payments-tef-expiry`, adiado nos testes; o relógio é controlado.
 */
@IntegrationTest
@Import(MutableClockConfiguration::class)
@Suppress("LongParameterList") // os beans do job e do apoio
class TefExpiryJobTest(
    @Autowired private val job: TefExpiryJob,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired transactions: TransactionTemplate,
    @Value("\${zeny.payments.tef.expiry.initial-delay}") private val initialDelay: Duration,
) {
    private val support = CardPaymentsTestSupport(payments, jdbc)
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Suppress("VarCouldBeVal") // o Spring injeta o campo lateinit
    @MockitoSpyBean
    private lateinit var expirations: PaymentIntentService

    @AfterEach
    fun tearDown() {
        reset(expirations)
    }

    @Test
    fun `an overdue TEF intent expires, one that has not expired yet stays pending`() {
        val overdue = support.intent(expiresIn = Duration.ofMinutes(1))
        val alive = support.intent(expiresIn = Duration.ofMinutes(30))
        clock.advance(Duration.ofMinutes(2))

        job.run()

        status(overdue) shouldBe PaymentIntentStatus.EXPIRED
        status(alive) shouldBe PaymentIntentStatus.PENDING
        job.run()
        status(overdue) shouldBe PaymentIntentStatus.EXPIRED
        status(alive) shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `an intent that was paid or declined before the validity is left as it is`() {
        val paid = support.intent(expiresIn = Duration.ofMinutes(1))
        payments.reportCardResult(paid, support.approved())
        val declined = support.intent(expiresIn = Duration.ofMinutes(1))
        payments.reportCardResult(declined, support.declined())
        clock.advance(Duration.ofMinutes(2))

        job.run()

        status(paid) shouldBe PaymentIntentStatus.SUCCEEDED
        status(declined) shouldBe PaymentIntentStatus.FAILED
    }

    @Test
    fun `an exception on one intent does not stop the others`() {
        val broken = support.intent(expiresIn = Duration.ofMinutes(1))
        val healthy = support.intent(expiresIn = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        // Só as intenções deste teste: as vencidas de outros testes no banco compartilhado vêm antes na fila do lote.
        parkOthers(listOf(broken, healthy))
        doThrow(IllegalStateException("falha de teste"))
            .`when`(expirations)
            .expire(broken, ExpiryProof.ValidityPassed)

        job.run()

        status(broken) shouldBe PaymentIntentStatus.PENDING
        status(healthy) shouldBe PaymentIntentStatus.EXPIRED
    }

    @Test
    fun `at most the batch is expired per run, the most overdue first, and none is left without a turn`() {
        val first = support.intent(expiresIn = Duration.ofMinutes(1))
        val second = support.intent(expiresIn = Duration.ofMinutes(2))
        val third = support.intent(expiresIn = Duration.ofMinutes(3))
        clock.advance(Duration.ofMinutes(10))
        val batchOfOne = jobWith(properties.tef.copy(expiry = properties.tef.expiry.copy(batchSize = 1)))
        // Só as intenções deste teste: as vencidas de outros testes no banco compartilhado vêm antes na fila.
        parkOthers(listOf(first, second, third))

        batchOfOne.run()

        listOf(first, second, third).map(::status) shouldBe
            listOf(PaymentIntentStatus.EXPIRED, PaymentIntentStatus.PENDING, PaymentIntentStatus.PENDING)
        batchOfOne.run()
        batchOfOne.run()
        listOf(first, second, third).map(::status) shouldBe List(3) { PaymentIntentStatus.EXPIRED }
    }

    @Test
    fun `an intent of another provider is not selected, and the validity proof does not expire it`() {
        val pix = fixtures.pending("10.00")
        clock.advance(Duration.ofDays(2))

        job.run()
        expirations.expire(PaymentIntentId(pix.id.value), ExpiryProof.ValidityPassed) shouldBe false

        status(PaymentIntentId(pix.id.value)) shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `the job is scheduled by the TEF expiry properties, locked by name and deferred in tests`() {
        val method = TefExpiryJob::class.java.getMethod("run")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.payments.tef.expiry.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.payments.tef.expiry.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "payments-tef-expiry"
        lock.name shouldBe TefExpiryJob.LOCK_NAME
        initialDelay shouldBe Duration.ofHours(24)
        properties.tef.expiry.interval shouldBe Duration.ofMinutes(1)
        properties.tef.expiry.batchSize shouldBe 50
    }

    private fun jobWith(tef: PaymentsProperties.Tef) =
        TefExpiryJob(intents, expirations, properties.copy(tef = tef), clock, transactionManager)

    /** Vence, antes do teste, as intenções TEF vencidas de outros testes (o banco é compartilhado). */
    private fun parkOthers(mine: List<PaymentIntentId>) {
        jdbc
            .sql(
                "SELECT id FROM payments.payment_intent WHERE provider = 'TEF' AND status = 'PENDING' " +
                    "AND expires_at <= :now",
            ).param("now", clock.instant().atOffset(java.time.ZoneOffset.UTC))
            .query(java.util.UUID::class.java)
            .list()
            .filterNotNull()
            .map { PaymentIntentId(it) }
            .filter { it !in mine }
            .forEach { expirations.expire(it, ExpiryProof.ValidityPassed) }
    }

    private fun status(id: PaymentIntentId): PaymentIntentStatus? = payments.intent(id)?.status
}
