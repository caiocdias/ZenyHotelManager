package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundCheckOutcome
import com.zeny.hotel.payments.application.RefundChecks
import com.zeny.hotel.payments.application.RefundObservation
import com.zeny.hotel.payments.application.RefundOutcome
import com.zeny.hotel.payments.application.UnsentProof
import com.zeny.hotel.payments.domain.PaymentRefundStatus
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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A concorrência na verificação das devoluções (Review Focus 1 e 2 da E16 do M7), com threads reais soltas por uma
 * barreira: duas verificações da mesma devolução `DEVOLVIDO` confirmam uma vez só, sem erro; a recusa de uma devolução
 * nunca enviada e o envio do pedido dela ao mesmo tempo nunca dão os dois (o `PUT` saído e a devolução recusada).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do apoio
class RefundCheckConcurrencyTest(
    @Autowired private val checks: RefundChecks,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
    @Autowired intents: PaymentIntentStore,
    @Autowired events: RefundEvents,
) : FakePspIntegrationTest() {
    private val fixtures = RefundCheckTestFixtures(payments, intents, transactions, jdbc, clock, events)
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
    fun `two simultaneous checks of the same refunded refund confirm it once, with no error`() {
        repeat(ROUNDS) { round ->
            val refund = fixtures.sent()
            fixtures.stubStatus(refund, "DEVOLVIDO")
            val barrier = CyclicBarrier(2)

            val outcomes =
                List(2) {
                    pool.submit<RefundCheckOutcome> {
                        barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        checks.check(refund.id)
                    }
                }.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }

            withClue("rodada ${round + 1}: $outcomes") {
                outcomes.count { it == RefundCheckOutcome.Confirmed } shouldBe 1
                // A outra lê a devolução antes (e não muda nada) ou depois da confirmação (e não tem o que fazer).
                outcomes.count { it == RefundCheckOutcome.Unchanged || it == RefundCheckOutcome.NotApplicable } shouldBe
                    1
                fixtures.row(refund).status shouldBe PaymentRefundStatus.SUCCEEDED
                fixtures.refunded(refund) shouldBe 1
            }
        }
    }

    @Test
    fun `two simultaneous applies of Refunded on the same refund give one Confirmed, one Unchanged and one event`() {
        repeat(ROUNDS) { round ->
            val refund = fixtures.requested()
            val barrier = CyclicBarrier(2)

            val outcomes =
                List(2) {
                    pool.submit<RefundOutcome> {
                        barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        refunds.apply(refund.id, RefundObservation.Refunded, fixtures.now())
                    }
                }.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }

            withClue("rodada ${round + 1}: $outcomes") {
                outcomes.count { it == RefundOutcome.Confirmed } shouldBe 1
                outcomes.count { it == RefundOutcome.Unchanged(PaymentRefundStatus.SUCCEEDED) } shouldBe 1
                fixtures.refunded(refund) shouldBe 1
            }
        }
    }

    @Test
    fun `refusing a never sent refund while its request is sent never gives both the write and the refusal`() {
        repeat(ROUNDS) { round ->
            val refund = fixtures.requested()
            FakePspTestServer.stubRefund(
                refund.endToEndId,
                refund.reference,
                FakePspTestServer.refund(
                    refund.reference,
                    RefundCheckTestFixtures.RETURN_ID,
                    refund.amount,
                    "EM_PROCESSAMENTO",
                ),
            )
            val requestId = fixtures.requestId(refund)
            val barrier = CyclicBarrier(2)

            val sending =
                pool.submit<RefundView> {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    payments.sendRefund(refund.id)
                }
            val refusing =
                pool.submit {
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    refunds.failUnsent(refund.id, "REQUEST_NOT_SENT", UnsentProof.NoMark(requestId))
                }
            sending.get(WAIT_SECONDS, TimeUnit.SECONDS)
            refusing.get(WAIT_SECONDS, TimeUnit.SECONDS)

            withClue("rodada ${round + 1}") {
                val written = FakePspServed.await("PUT", refund.path, atLeast = 0)
                val refused = fixtures.row(refund).status == PaymentRefundStatus.FAILED
                (written == 1 && refused) shouldBe false
                (written == 0 && !refused) shouldBe false
                if (refused) fixtures.failed(refund) shouldBe 1
            }
        }
    }

    private companion object {
        const val WAIT_SECONDS = 20L
        const val ROUNDS = 5
    }
}
