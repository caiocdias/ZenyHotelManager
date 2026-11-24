package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.ProviderRequestCounts
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A tomada atômica com prazo (D3 da E14 do M7): o compare-and-set de escrita e o de conciliação, cada um em transação
 * própria, dão o pedido a uma execução só; a conciliação espera o prazo vencer e o backoff passar; o reenvio só renova
 * com o token vigente; a fila não devolve pedido com prazo vigente; a contagem por situação traz a marca.
 */
@IntegrationTest
class PaymentProviderRequestClaimTest(
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired jdbc: JdbcClient,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)
    private val policy = PaymentRetryPolicy()
    private val t0 = fixtures.now()
    private var created = 0L

    @Test
    fun `of two simultaneous write claims on one request exactly one wins`() {
        val request = pendingRequest()
        val tokens =
            concurrently { store.tryClaimWrite(request.id, at(0), at(1), PaymentProviderEnvironment.HOMOLOGATION) }

        val winner = tokens.filterNotNull().single()
        val claimed = checkNotNull(store.find(request.id))
        claimed.inFlight shouldBe true
        claimed.claimToken shouldBe winner
        claimed.claimedUntil shouldBe at(1)
        claimed.claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        claimed.attempts shouldBe 0
    }

    @Test
    fun `a write claim needs a pending request, without mark, already due`() {
        val claimed = pendingRequest().also { claimWrite(it.id) }
        store.tryClaimWrite(claimed.id, at(5), at(6), PaymentProviderEnvironment.HOMOLOGATION) shouldBe null

        val backingOff = pendingRequest().also { claimWrite(it.id) }
        change(backingOff.id) { it.recordFailure("UNAVAILABLE", false, true, at(0), policy) }
        store.tryClaimWrite(backingOff.id, at(0), at(1), PaymentProviderEnvironment.HOMOLOGATION) shouldBe null
        store.tryClaimWrite(backingOff.id, at(1), at(2), PaymentProviderEnvironment.HOMOLOGATION).shouldNotBeNull()

        val failed = pendingRequest()
        change(failed.id) { it.recordFailure("VALIDATION", false, false, at(0), policy) }
        store.tryClaimWrite(failed.id, at(5), at(6), PaymentProviderEnvironment.HOMOLOGATION) shouldBe null
    }

    @Test
    fun `a reconciliation claim waits for the deadline and the backoff and needs the mark`() {
        val request = pendingRequest()
        store.tryClaimReconciliation(request.id, at(5), at(6)) shouldBe null

        val writeToken = claimWrite(request.id)
        store.tryClaimReconciliation(request.id, at(0), at(2)) shouldBe null
        store.tryClaimReconciliation(request.id, at(1), at(2)) shouldBe null

        val token = store.tryClaimReconciliation(request.id, at(2), at(3)).shouldNotBeNull()
        token shouldNotBe writeToken
        val reconciling = checkNotNull(store.find(request.id))
        reconciling.claimToken shouldBe token
        reconciling.claimedUntil shouldBe at(3)
        reconciling.inFlight shouldBe true
        reconciling.claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        store.tryClaimReconciliation(request.id, at(2), at(3)) shouldBe null

        val backingOff = pendingRequest().also { claimWrite(it.id) }
        change(backingOff.id) { it.recordFailure("UNKNOWN_OUTCOME", true, true, at(0), policy) }
        store.tryClaimReconciliation(backingOff.id, at(0) + Duration.ofSeconds(30), at(2)) shouldBe null
        store.tryClaimReconciliation(backingOff.id, at(1), at(2)).shouldNotBeNull()
    }

    @Test
    fun `of two simultaneous reconciliation claims after the deadline exactly one wins`() {
        val request = pendingRequest().also { claimWrite(it.id) }
        val tokens = concurrently { store.tryClaimReconciliation(request.id, at(2), at(3)) }

        tokens.filterNotNull() shouldHaveSize 1
        checkNotNull(store.find(request.id)).claimToken shouldBe tokens.filterNotNull().single()
    }

    @Test
    fun `renewing for a resend needs the current token`() {
        val request = pendingRequest()
        val writeToken = claimWrite(request.id)
        val reconcileToken = store.tryClaimReconciliation(request.id, at(2), at(3)).shouldNotBeNull()

        store.renewForResend(request.id, writeToken, at(4), PaymentProviderEnvironment.PRODUCTION) shouldBe null
        store.renewForResend(request.id, UuidV7.generate(), at(4), PaymentProviderEnvironment.PRODUCTION) shouldBe null

        val renewed = store.renewForResend(request.id, reconcileToken, at(4), PaymentProviderEnvironment.PRODUCTION)
        renewed.shouldNotBeNull() shouldNotBe reconcileToken
        val resending = checkNotNull(store.find(request.id))
        resending.claimToken shouldBe renewed
        resending.claimedUntil shouldBe at(4)
        resending.claimedEnvironment shouldBe PaymentProviderEnvironment.PRODUCTION
        resending.inFlight shouldBe true
        store.renewForResend(request.id, reconcileToken, at(5), PaymentProviderEnvironment.PRODUCTION) shouldBe null

        change(request.id) { it.recordFailure("VALIDATION", true, false, at(2), policy) }
        store.renewForResend(request.id, renewed, at(5), PaymentProviderEnvironment.PRODUCTION) shouldBe null
    }

    @Test
    fun `the queue gives pending requests already due and without a running deadline, oldest first`() {
        val free = pendingRequest()
        val claimed = pendingRequest().also { claimWrite(it.id) }
        val backingOff = pendingRequest()
        change(backingOff.id) { it.recordFailure("UNAVAILABLE", false, true, at(0), policy) }
        val failed = pendingRequest()
        change(failed.id) { it.recordFailure("VALIDATION", false, false, at(0), policy) }
        val mine = setOf(free.id, claimed.id, backingOff.id, failed.id)

        store.dueIds(at(0), LIMIT).filter { it in mine } shouldContainExactly listOf(free.id)
        store.dueIds(at(1), LIMIT).filter { it in mine } shouldContainExactly listOf(free.id, backingOff.id)
        store.dueIds(at(2), LIMIT).filter { it in mine } shouldContainExactly listOf(free.id, claimed.id, backingOff.id)
    }

    @Test
    fun `the queue can be limited to some providers, and an empty list gives nothing`() {
        val other = PaymentProviderCode("DUE_" + PaymentIdentifiers.newServerReference().take(SUFFIX).uppercase())
        val pix = pendingRequest()
        val elsewhere = pendingRequest(other)
        val mine = setOf(pix.id, elsewhere.id)

        store.dueIds(at(0), LIMIT, listOf(other)).filter { it in mine } shouldContainExactly listOf(elsewhere.id)
        store.dueIds(at(0), LIMIT, listOf(PaymentIntentFixtures.PIX_TEST, other)).filter { it in mine } shouldBe
            listOf(pix.id, elsewhere.id)
        store.dueIds(at(0), LIMIT, emptyList()) shouldBe emptyList()
    }

    @Test
    fun `the counts per status of a provider bring the requests with the mark`() {
        val provider = PaymentProviderCode("CNT_" + PaymentIdentifiers.newServerReference().take(SUFFIX).uppercase())
        store.countByStatus(provider) shouldBe ProviderRequestCounts(0, 0, 0, 0, 0)

        pendingRequest(provider)
        pendingRequest(provider).also { claimWrite(it.id) }
        pendingRequest(provider).also {
            claimWrite(it.id)
            change(it.id) { r -> r.markSent(PaymentIdentifiers.newServerReference(), at(0)) }
        }
        pendingRequest(provider).also {
            claimWrite(it.id)
            change(it.id) { r -> r.recordFailure("VALIDATION", true, false, at(0), policy) }
        }
        pendingRequest(provider).also {
            change(it.id) { r -> r.recordFailure("VALIDATION", false, false, at(0), policy) }
            change(it.id) { r -> r.dismiss(at(0)) }
        }

        store.countByStatus(provider) shouldBe ProviderRequestCounts(2, 1, 1, 1, 2)
    }

    @Test
    fun `a dismissed request that kept the mark is not counted as in flight`() {
        val provider = PaymentProviderCode("CNT_" + PaymentIdentifiers.newServerReference().take(SUFFIX).uppercase())
        val abandoned = pendingRequest(provider)
        claimWrite(abandoned.id)
        change(abandoned.id) { r -> r.recordFailure("UNKNOWN_OUTCOME", true, false, at(0), policy) }
        change(abandoned.id) { r -> r.dismiss(at(0)) }
        checkNotNull(store.find(abandoned.id)).inFlight shouldBe true

        store.countByStatus(provider) shouldBe ProviderRequestCounts(0, 0, 0, 1, 0)
    }

    /**
     * Um pedido pendente novo, criado (e devido) um pouco antes de [t0], na ordem das chamadas: a fila desempata pela
     * criação.
     */
    private fun pendingRequest(provider: PaymentProviderCode = PaymentIntentFixtures.PIX_TEST): PaymentProviderRequest {
        val intent = intent(provider)
        val createdAt = t0 - Duration.ofSeconds(1) + Duration.ofMillis(created++)
        return checkNotNull(
            transactions.execute {
                store.recordIfAbsent(
                    PaymentProviderRequest.charge(
                        intent.id,
                        intent.provider,
                        checkNotNull(intent.providerReference),
                        createdAt,
                    ),
                )
            },
        )
    }

    private fun intent(provider: PaymentProviderCode): PaymentIntent =
        checkNotNull(
            transactions.execute {
                PaymentIntent
                    .start(
                        PaymentIntentFixtures.PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of("10.00"),
                        provider,
                        null,
                        t0,
                        t0 + Duration.ofHours(1),
                    ).apply { markPending(PaymentIdentifiers.newServerReference()) }
                    .also { created ->
                        intents.add(created)
                        intents.flush()
                    }
            },
        )

    private fun claimWrite(id: UUID): UUID =
        checkNotNull(store.tryClaimWrite(id, at(0), at(1), PaymentProviderEnvironment.HOMOLOGATION))

    private fun change(
        id: UUID,
        transition: (PaymentProviderRequest) -> Unit,
    ) {
        transactions.executeWithoutResult {
            val request = checkNotNull(store.findForUpdate(id))
            transition(request)
            store.save(request)
        }
    }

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

    /** [minutes] minutos depois do início do teste. */
    private fun at(minutes: Long): Instant = t0 + Duration.ofMinutes(minutes)

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val LIMIT = 10_000
        const val SUFFIX = 20
    }
}
