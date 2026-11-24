package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentRequestJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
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
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * O job do envio dos pedidos ao provedor (D8 da E14 do M7): roda o `sendDue` fora de transação, sob a trava
 * `payments-requests-send`, agendado por `zeny.payments.requests.*`; nos testes, o agendamento fica adiado (como o da
 * FNRH), e o teste o chama.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do job e do apoio
class PaymentRequestJobTest(
    @Autowired private val job: PaymentRequestJob,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Value("\${zeny.payments.requests.initial-delay}") private val initialDelay: Duration,
    @Autowired clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
    @Autowired store: PaymentProviderRequestStore,
    @Autowired intents: PaymentIntentStore,
) : FakePspIntegrationTest() {
    private val fixtures = PaymentRequestSendFixtures(intents, refunds, requests, store, transactions, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `the job sends the due request outside a transaction and leaves it SENT`() {
        iam.enableFakePsp()
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, PaymentRequestSendFixtures.AMOUNT)

        job.send()

        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }

    @Test
    fun `without configuration the job sends nothing and spends nothing`() {
        val charge = fixtures.charge()

        job.send()

        fixtures.row(charge.id).attempts shouldBe 0
        fixtures.row(charge.id).version shouldBe 0
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `the job is scheduled by the requests properties, locked by name for a full batch and deferred in tests`() {
        val method = PaymentRequestJob::class.java.getMethod("send")
        val scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled::class.java).shouldNotBeNull()
        scheduled.fixedDelayString shouldBe "\${zeny.payments.requests.interval}"
        scheduled.initialDelayString shouldBe "\${zeny.payments.requests.initial-delay}"
        val lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock::class.java).shouldNotBeNull()
        lock.name shouldBe "payments-requests-send"
        lock.name shouldBe PaymentRequestJob.LOCK_NAME
        lock.lockAtMostFor shouldBe "PT1H"
        initialDelay shouldBe Duration.ofHours(24)
    }
}
