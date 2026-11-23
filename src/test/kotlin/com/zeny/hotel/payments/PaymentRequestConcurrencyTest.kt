package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.RequestSkipReason
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A concorrência no envio dos pedidos ao provedor (Review Focus 1 da E14 do M7), com threads reais, sem transação de
 * fora e contando os pedidos no WireMock: com a escrita ainda no ar (atraso menor que o prazo de leitura), nem o job
 * nem outro envio direto consultam ou criam; e o envio direto e o job ao mesmo tempo, soltos por uma barreira, criam a
 * cobrança uma vez só.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestConcurrencyTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
    @Autowired store: PaymentProviderRequestStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired refundStore: PaymentRefundStore,
    @Autowired connections: PaymentProviderConnectionSource,
    @Autowired integrated: IntegratedPaymentProviders,
    @Autowired recorder: PaymentRequestRecorder,
    @Autowired integrationLog: PaymentIntegrationLog,
    @Autowired properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    private val fixtures = PaymentRequestSendFixtures(intents, refunds, requests, store, transactions, jdbc, clock)
    private val senders =
        PaymentRequestSenders(
            store,
            connections,
            integrated,
            recorder,
            intents,
            refundStore,
            integrationLog,
            clock,
            properties,
        )
    private val pool: ExecutorService = Executors.newFixedThreadPool(2)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        pool.shutdownNow()
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `while the write is in the air the job neither queries nor creates, and exactly one PUT goes out`() {
        val charge = fixtures.charge()
        FakePspServed.stub(
            "PUT",
            charge.path,
            CREATED,
            FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT),
            delayMs = IN_AIR_DELAY_MS,
        )
        val calling = CountDownLatch(1)
        val direct = senders.withAdapterConnections(senders.observedConnections { calling.countDown() })

        val writing = pool.submit<RequestSendOutcome> { direct.send(charge.id) }
        calling.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true

        // O PUT está no ar: o job e outro envio direto rodam agora, antes da resposta.
        sender.sendDue()
        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED)
        writing.isDone shouldBe false
        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.PENDING

        writing.get(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe RequestSendOutcome.Sent(charge.txid)
        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
        FakePspServed.await("PUT", charge.path) shouldBe 1
        FakePspServed.count("GET", charge.path) shouldBe 0
    }

    @Test
    fun `a direct send and the job released together on the same request create the charge exactly once`() {
        repeat(ROUNDS) { round ->
            val charge = fixtures.charge()
            FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
            val barrier = CyclicBarrier(2)

            val direct =
                pool.submit<RequestSendOutcome> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    sender.send(charge.id)
                }
            val due =
                pool.submit<Unit> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    sender.sendDue()
                }
            val outcome = direct.get(WAIT_SECONDS, TimeUnit.SECONDS)
            due.get(WAIT_SECONDS, TimeUnit.SECONDS)

            withClue("rodada ${round + 1}: $outcome") {
                fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
                FakePspServed.await("PUT", charge.path) shouldBe 1
                FakePspServed.count("GET", charge.path) shouldBe 0
            }
        }
    }

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val CREATED = 201
        const val WAIT_SECONDS = 15L
        const val ROUNDS = 5
    }
}
