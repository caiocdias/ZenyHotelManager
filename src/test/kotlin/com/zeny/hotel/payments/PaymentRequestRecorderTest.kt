package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.ProviderWriteResult
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * A gravação do resultado de um envio ao provedor (D6 da E14 do M7): cada método do recorder só se aplica a um pedido
 * ainda pendente com o `claim_token` da execução, numa transação própria e com uma entrada `payments.request.send`
 * (ator: o sistema), sem a referência nem o id remoto no retrato. Token antigo ou pedido já resolvido: nada muda e nada
 * vai à trilha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class PaymentRequestRecorderTest(
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired jdbc: JdbcClient,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Test
    fun `sent records SENT with the remote id, without mark nor claim, and one system trail entry`() {
        val (id, token) = claimedForWrite()
        val remoteRef = PaymentIdentifiers.newServerReference()

        recorder.sent(id, token, ProviderWriteResult(remoteRef)) shouldBe true

        val request = row(id)
        request.status shouldBe ProviderRequestStatus.SENT
        request.remoteRef shouldBe remoteRef
        request.sentAt shouldBe request.updatedAt
        request.inFlight shouldBe false
        request.claimedEnvironment shouldBe null
        request.claimToken shouldBe null
        request.claimedUntil shouldBe null
        val trail = fixtures.trail(SEND, id).single()
        trail.entityType shouldBe "payments.request"
        trail.userId shouldBe null
        checkNotNull(trail.before) shouldContain "PENDING"
        checkNotNull(trail.after) shouldContain "SENT"
        listOf(trail.before, trail.after).forEach { state ->
            state shouldNotContain request.idempotencyReference
            state shouldNotContain remoteRef
            state shouldNotContain token.toString()
            state shouldNotContain "HOMOLOGATION"
        }
    }

    @Test
    fun `a temporary failure counts the attempt, schedules by the policy and respects keepMark`() {
        val (kept, keptToken) = claimedForWrite()
        val before = Instant.now()
        recorder.failed(kept, keptToken, "UNKNOWN_OUTCOME", temporary = true, keepMark = true) shouldBe true
        val after = Instant.now()

        val retrying = row(kept)
        retrying.status shouldBe ProviderRequestStatus.PENDING
        retrying.attempts shouldBe 1
        retrying.lastFailure shouldBe "UNKNOWN_OUTCOME"
        retrying.nextAttemptAt shouldBeGreaterThanOrEqualTo before.plus(Duration.ofMinutes(1)).minusMillis(1)
        retrying.nextAttemptAt shouldBeLessThanOrEqualTo after.plus(Duration.ofMinutes(1))
        retrying.inFlight shouldBe true
        retrying.claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        retrying.claimToken shouldBe null
        retrying.claimedUntil shouldBe null
        fixtures.trail(SEND, kept) shouldHaveSize 1

        val (dropped, droppedToken) = claimedForWrite()
        recorder.failed(dropped, droppedToken, "UNAVAILABLE", temporary = true, keepMark = false) shouldBe true
        val cleared = row(dropped)
        cleared.status shouldBe ProviderRequestStatus.PENDING
        cleared.inFlight shouldBe false
        cleared.claimedEnvironment shouldBe null
        cleared.claimToken shouldBe null
    }

    @Test
    fun `the eighth temporary failure turns the request FAILED, one trail entry per failure`() {
        val id = enqueued()
        val start = Instant.now()
        repeat(MAX_ATTEMPTS) { attempt ->
            // Cada tomada num instante depois do backoff máximo (1 h) da anterior.
            val at = start + Duration.ofHours(2L * (attempt + 1))
            val token = checkNotNull(store.tryClaimWrite(id, at, at + Duration.ofMinutes(1), HOMOLOGATION))
            recorder.failed(id, token, "SERVER_ERROR", temporary = true, keepMark = false) shouldBe true
            withClue("tentativa ${attempt + 1}") {
                val request = row(id)
                request.attempts shouldBe attempt + 1
                request.status shouldBe
                    if (attempt + 1 < MAX_ATTEMPTS) ProviderRequestStatus.PENDING else ProviderRequestStatus.FAILED
            }
        }
        row(id).lastFailure shouldBe "SERVER_ERROR"
        fixtures.trail(SEND, id) shouldHaveSize MAX_ATTEMPTS
    }

    @Test
    fun `a permanent failure turns the request FAILED at once, counting the attempt and respecting keepMark`() {
        val (kept, keptToken) = claimedForWrite()
        recorder.failed(kept, keptToken, "FORBIDDEN", temporary = false, keepMark = true) shouldBe true
        val failed = row(kept)
        failed.status shouldBe ProviderRequestStatus.FAILED
        failed.attempts shouldBe 1
        failed.lastFailure shouldBe "FORBIDDEN"
        failed.inFlight shouldBe true
        failed.claimToken shouldBe null

        val (dropped, droppedToken) = claimedForWrite()
        recorder.failed(dropped, droppedToken, "VALIDATION", temporary = false, keepMark = false) shouldBe true
        row(dropped).status shouldBe ProviderRequestStatus.FAILED
        row(dropped).inFlight shouldBe false
    }

    @Test
    fun `a local failure turns the request FAILED without mark and without an attempt`() {
        val (id, token) = claimedForWrite()

        recorder.failedLocally(id, token, "CAPABILITY_MISSING") shouldBe true

        val request = row(id)
        request.status shouldBe ProviderRequestStatus.FAILED
        request.attempts shouldBe 0
        request.lastFailure shouldBe "CAPABILITY_MISSING"
        request.inFlight shouldBe false
        request.claimToken shouldBe null
        fixtures.trail(SEND, id).single().userId shouldBe null
    }

    @Test
    fun `released gives the claim back without spending an attempt, clearing the mark only with clearMark`() {
        val (cleared, clearedToken) = claimedForWrite()
        recorder.released(cleared, clearedToken, clearMark = true) shouldBe true
        val free = row(cleared)
        free.status shouldBe ProviderRequestStatus.PENDING
        free.attempts shouldBe 0
        free.lastFailure shouldBe null
        free.inFlight shouldBe false
        free.claimedEnvironment shouldBe null
        free.claimToken shouldBe null
        free.claimedUntil shouldBe null
        fixtures.trail(SEND, cleared) shouldHaveSize 1

        val (kept, keptToken) = claimedForWrite()
        recorder.released(kept, keptToken, clearMark = false) shouldBe true
        val marked = row(kept)
        marked.attempts shouldBe 0
        marked.inFlight shouldBe true
        marked.claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        marked.claimToken shouldBe null
        marked.claimedUntil shouldBe null
    }

    @Test
    fun `released without clearing the mark changes no snapshot and leaves no trail entry`() {
        val (kept, keptToken) = claimedForWrite()

        recorder.released(kept, keptToken, clearMark = false) shouldBe true

        row(kept).claimToken shouldBe null
        fixtures.trail(SEND, kept).shouldBeEmpty()
    }

    @Test
    fun `a late result of the run that lost the claim changes nothing and leaves no trail`() {
        val id = enqueued()
        val now = Instant.now()
        val stale = checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofSeconds(1), HOMOLOGATION))
        // O prazo da primeira execução venceu: outra toma o pedido para a conciliação.
        val later = now + Duration.ofMinutes(1)
        val current = checkNotNull(store.tryClaimReconciliation(id, later, later + Duration.ofMinutes(1)))
        val untouched = row(id)

        recorder.sent(id, stale, ProviderWriteResult(PaymentIdentifiers.newServerReference())) shouldBe false
        recorder.failed(id, stale, "UNAVAILABLE", temporary = true, keepMark = false) shouldBe false
        recorder.failedLocally(id, stale, "REQUEST_INVALID") shouldBe false
        recorder.released(id, stale, clearMark = true) shouldBe false

        val after = row(id)
        after.status shouldBe ProviderRequestStatus.PENDING
        after.version shouldBe untouched.version
        after.claimToken shouldBe current
        after.attempts shouldBe 0
        fixtures.trail(SEND, id).shouldBeEmpty()

        recorder.sent(id, current, ProviderWriteResult(PaymentIdentifiers.newServerReference())) shouldBe true
        fixtures.trail(SEND, id) shouldHaveSize 1
    }

    @Test
    fun `a result for a request already SENT changes nothing and leaves no trail`() {
        val (id, token) = claimedForWrite()
        val remoteRef = PaymentIdentifiers.newServerReference()
        recorder.sent(id, token, ProviderWriteResult(remoteRef)) shouldBe true
        val sent = row(id)

        recorder.sent(id, token, ProviderWriteResult(PaymentIdentifiers.newServerReference())) shouldBe false
        recorder.failed(id, token, "UNAVAILABLE", temporary = true, keepMark = false) shouldBe false
        recorder.released(id, token, clearMark = true) shouldBe false
        recorder.failedLocally(id, token, "REQUEST_INVALID") shouldBe false

        val after = row(id)
        after.status shouldBe ProviderRequestStatus.SENT
        after.remoteRef shouldBe remoteRef
        after.version shouldBe sent.version
        fixtures.trail(SEND, id) shouldHaveSize 1
    }

    @Test
    fun `an unknown token on a pending request without claim changes nothing`() {
        val id = enqueued()

        recorder.released(id, UuidV7.generate(), clearMark = true) shouldBe false

        row(id).version shouldBe 0
        fixtures.trail(SEND, id).shouldBeEmpty()
    }

    /** Um pedido de cobrança novo, pendente e devido. */
    private fun enqueued(): UUID = requests.enqueueCharge(fixtures.pending("10.00").id).id

    /** Um pedido tomado para a escrita agora, em homologação, e o token da tomada. */
    private fun claimedForWrite(): Pair<UUID, UUID> {
        val id = enqueued()
        val now = Instant.now()
        return id to checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), HOMOLOGATION))
    }

    private fun row(id: UUID): PaymentProviderRequest = checkNotNull(store.find(id))

    private companion object {
        const val SEND = "payments.request.send"
        const val MAX_ATTEMPTS = 8
        val HOMOLOGATION = PaymentProviderEnvironment.HOMOLOGATION
    }
}
