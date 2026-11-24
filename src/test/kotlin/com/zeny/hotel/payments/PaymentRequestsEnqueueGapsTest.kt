package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lacunas do enfileiramento dos pedidos ao provedor (E14 do M7) atacadas pelo testador: dois `enqueueRefund`
 * simultâneos da mesma devolução e o `recordIfAbsent` cujo conflito vem só do único parcial por recurso (outra
 * referência para a mesma intenção), que nunca pode deixar dois pedidos para o mesmo recurso.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class PaymentRequestsEnqueueGapsTest(
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
    @Autowired intents: PaymentIntentStore,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Test
    fun `two simultaneous enqueueRefund of one refund give the same request`() {
        repeat(ROUNDS) {
            val intent = fixtures.succeeded("50.00")
            val refund = refunds.request(intent.id, Money.of("20.00"))

            val ids = concurrently { requests.enqueueRefund(refund.id).id }

            ids.toSet().size shouldBe 1
            requestsOf("refund_id = :key", refund.id) shouldBe 1L
        }
    }

    @Test
    fun `a charge request with another reference for an intent already queued never becomes a second request`() {
        val intent = fixtures.pending("10.00")
        val first = requests.enqueueCharge(intent.id)
        val other =
            PaymentProviderRequest.charge(
                intent.id,
                intent.provider,
                PaymentIdentifiers.newServerReference(),
                Instant.now().truncatedTo(ChronoUnit.MICROS),
            )

        val result = runCatching { transactions.execute { store.recordIfAbsent(other) } }

        requestsOf("payment_intent_id = :key", intent.id.value) shouldBe 1L
        // Se não lança, devolve o pedido que já existe, nunca o novo.
        result.getOrNull()?.id?.let { it shouldBe first.id }
    }

    private fun requestsOf(
        condition: String,
        key: Any,
    ): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.provider_request WHERE $condition")
            .param("key", key)
            .query(Long::class.java)
            .single()

    private fun <T> concurrently(action: () -> T): List<T> {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        return try {
            List(2) {
                pool.submit(
                    Callable {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        action()
                    },
                )
            }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private companion object {
        const val ROUNDS = 5
        const val TIMEOUT_SECONDS = 30L
    }
}
