package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.DomainException
import com.zeny.hotel.shared.ErrorKind
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O enfileiramento e o tratamento à mão dos pedidos ao provedor (D7 da E14 do M7): `enqueueCharge` e `enqueueRefund`
 * derivam provedor, referência e devolução do que está gravado e devolvem o mesmo pedido quando repetidos, inclusive
 * simultâneos; `retry` e `dismiss` exigem `payments.integration.manage`, só valem para `FAILED` e deixam uma entrada de
 * trilha sem referência nem dado pessoal.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans que o teste usa
class PaymentRequestsTest(
    @Autowired private val requests: PaymentRequests,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val retryPolicy: PaymentRetryPolicy,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)
    private val policy = PaymentRetryPolicy()

    @Test
    fun `enqueueCharge derives provider and reference from the intent and repeating it gives the same request`() {
        val intent = fixtures.pending("10.00")

        val first = requests.enqueueCharge(intent.id)
        first.operation shouldBe ProviderRequestOperation.CREATE_PIX_CHARGE
        first.provider shouldBe PaymentIntentFixtures.PIX_TEST
        first.intentId shouldBe intent.id
        first.refundId shouldBe null
        first.status shouldBe ProviderRequestStatus.PENDING
        first.attempts shouldBe 0
        first.inFlight shouldBe false
        referenceOf(first.id) shouldBe intent.providerReference

        requests.enqueueCharge(intent.id).id shouldBe first.id
        requestsOf(intent.id) shouldBe 1L

        val trail = fixtures.trail("payments.request.enqueue", first.id).single()
        trail.entityType shouldBe "payments.request"
        trail.userId shouldBe null
        trail.before shouldBe null
        checkNotNull(trail.after) shouldContain "CREATE_PIX_CHARGE"
        trail.after shouldNotContain checkNotNull(intent.providerReference)
    }

    @Test
    fun `two simultaneous enqueueCharge of one intent give the same request`() {
        repeat(ROUNDS) {
            val intent = fixtures.pending("10.00")
            val ids = concurrently { requests.enqueueCharge(intent.id).id }
            ids.toSet().size shouldBe 1
            requestsOf(intent.id) shouldBe 1L
        }
    }

    @Test
    fun `enqueueCharge refuses a manual or settled intent, one without validity or without a server reference`() {
        val cases =
            mapOf(
                "MANUAL" to manualIntent(),
                "SUCCEEDED" to fixtures.succeeded("10.00"),
                "FAILED" to fixtures.failed("10.00"),
                "EXPIRED" to fixtures.expired("10.00"),
                "sem validade" to
                    integratedIntent(
                        expires = false,
                        reference = PaymentIdentifiers.newServerReference(),
                    ),
                "sem referência" to integratedIntent(expires = true, reference = null),
                "referência de fora" to integratedIntent(expires = true, reference = "TXID-123.abc"),
            )
        cases.forEach { (name, intent) ->
            withClue(name) {
                shouldThrow<IllegalArgumentException> { requests.enqueueCharge(intent.id) }
                requestsOf(intent.id) shouldBe 0L
            }
        }
        shouldThrow<IllegalArgumentException> { requests.enqueueCharge(PaymentIntentId(UuidV7.generate())) }
    }

    @Test
    fun `enqueueRefund derives everything from the refund and repeating it gives the same request`() {
        val intent = fixtures.succeeded("50.00")
        val refund = refunds.request(intent.id, Money.of("20.00"))

        val first = requests.enqueueRefund(refund.id)
        first.operation shouldBe ProviderRequestOperation.REFUND
        first.refundId shouldBe refund.id
        first.intentId shouldBe intent.id
        first.provider shouldBe PaymentIntentFixtures.PIX_TEST
        first.status shouldBe ProviderRequestStatus.PENDING
        referenceOf(first.id) shouldBe refund.reference

        requests.enqueueRefund(refund.id).id shouldBe first.id
        requestsOf(intent.id) shouldBe 1L
        checkNotNull(fixtures.trail("payments.request.enqueue", first.id).single().after) shouldNotContain
            refund.reference
    }

    @Test
    fun `enqueueRefund refuses a refund that is not requested or of an intent without endToEndId`() {
        val intent = fixtures.succeeded("50.00")
        val confirmed = refunds.request(intent.id, Money.of("10.00")).also { refunds.confirm(it.id, fixtures.now()) }
        val failed =
            refunds
                .request(
                    intent.id,
                    Money.of("10.00"),
                ).also { refunds.fail(it.id, "VALIDATION", fixtures.now()) }
        val withoutProof =
            integratedIntent(expires = true, reference = PaymentIdentifiers.newServerReference(), settle = true)
        val unproved = refunds.request(withoutProof.id, Money.of("1.00"))

        mapOf(
            "SUCCEEDED" to confirmed.id,
            "FAILED" to failed.id,
            "sem endToEndId" to unproved.id,
        ).forEach { (name, id) ->
            withClue(name) { shouldThrow<IllegalArgumentException> { requests.enqueueRefund(id) } }
        }
        requestsOf(intent.id) shouldBe 0L
        requestsOf(withoutProof.id) shouldBe 0L
        shouldThrow<IllegalArgumentException> { requests.enqueueRefund(UuidV7.generate()) }
    }

    @Test
    fun `retry and dismiss need payments integration manage`() {
        val request = failedRequest(keepMark = false)
        val nobody = iam.createUser().id
        listOf<(UUID) -> Unit>({ requests.retry(it) }, { requests.dismiss(it) }).forEach { action ->
            val error = actingAs(nobody) { shouldThrow<DomainException> { action(request) } }
            error.kind shouldBe ErrorKind.PERMISSION_DENIED
            error.code.value shouldBe "PERMISSION_DENIED"
        }
        checkNotNull(store.find(request)).status shouldBe ProviderRequestStatus.FAILED
        fixtures.trail("payments.request.retry", request).shouldBeEmpty()
        fixtures.trail("payments.request.dismiss", request).shouldBeEmpty()
    }

    @Test
    fun `retry and dismiss only take a failed request`() {
        val manager = manager()
        val pending = requests.enqueueCharge(fixtures.pending("10.00").id).id
        val dismissed = failedRequest(keepMark = false).also { actingAs(manager) { requests.dismiss(it) } }
        listOf(pending, dismissed).forEach { id ->
            listOf<(UUID) -> Unit>({ requests.retry(it) }, { requests.dismiss(it) }).forEach { action ->
                val error = actingAs(manager) { shouldThrow<DomainException> { action(id) } }
                error.kind shouldBe ErrorKind.CONFLICT
                error.code shouldBe PaymentsErrorCodes.PAYMENT_REQUEST_INVALID_TRANSITION
            }
        }
        val unknown = actingAs(manager) { shouldThrow<DomainException> { requests.retry(UuidV7.generate()) } }
        unknown.kind shouldBe ErrorKind.NOT_FOUND
        unknown.code shouldBe PaymentsErrorCodes.PAYMENT_REQUEST_NOT_FOUND
    }

    @Test
    fun `retry brings a failed request back keeping the mark, and dismiss closes one, each with one trail entry`() {
        val manager = manager()
        val marked = failedRequest(keepMark = true)

        val retried = actingAs(manager) { requests.retry(marked) }
        retried.status shouldBe ProviderRequestStatus.PENDING
        retried.attempts shouldBe 0
        retried.inFlight shouldBe true
        retried.lastFailure shouldBe null
        checkNotNull(store.find(marked)).claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION

        val retryTrail = fixtures.trail("payments.request.retry", marked).single()
        retryTrail.entityType shouldBe "payments.request"
        retryTrail.userId shouldBe manager.value
        checkNotNull(retryTrail.before) shouldContain "FAILED"
        retryTrail.before shouldContain "VALIDATION"
        checkNotNull(retryTrail.after) shouldContain "PENDING"
        listOf(retryTrail.before, retryTrail.after).forEach { state ->
            state shouldNotContain checkNotNull(referenceOf(marked))
            state shouldNotContain "HOMOLOGATION"
        }

        val closing = failedRequest(keepMark = false)
        val dismissed = actingAs(manager) { requests.dismiss(closing) }
        dismissed.status shouldBe ProviderRequestStatus.DISMISSED
        val dismissTrail = fixtures.trail("payments.request.dismiss", closing).single()
        checkNotNull(dismissTrail.after) shouldContain "DISMISSED"
        dismissTrail.after shouldNotContain checkNotNull(referenceOf(closing))
    }

    @Test
    fun `the request properties and the retry policy come with the FNRH defaults`() {
        val expected =
            PaymentsProperties.Requests(
                interval = Duration.ofMinutes(1),
                initialDelay = Duration.ofMinutes(1),
                batchSize = 50,
                maxAttempts = 8,
                initialBackoff = Duration.ofMinutes(1),
                maxBackoff = Duration.ofHours(1),
                claimMargin = Duration.ofSeconds(10),
            )
        // Nos testes, o job fica adiado (src/test/resources/config/application.yaml); o resto é o padrão.
        properties.requests shouldBe expected.copy(initialDelay = Duration.ofHours(24))
        PaymentsProperties().requests shouldBe expected
        retryPolicy shouldBe PaymentRetryPolicy(8, Duration.ofMinutes(1), Duration.ofHours(1))
    }

    /** Um pedido de cobrança que falhou de vez (`VALIDATION`), com a marca de escrita se [keepMark]. */
    private fun failedRequest(keepMark: Boolean): UUID {
        val id = requests.enqueueCharge(fixtures.pending("10.00").id).id
        val now = fixtures.now()
        checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), PaymentProviderEnvironment.HOMOLOGATION))
        transactions.executeWithoutResult {
            val request = checkNotNull(store.findForUpdate(id))
            request.recordFailure("VALIDATION", keepMark, temporary = false, now, policy)
            store.save(request)
        }
        return id
    }

    private fun manualIntent(): PaymentIntent =
        save(
            PaymentIntent
                .start(
                    PaymentIntentFixtures.PURPOSE,
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of("10.00"),
                    PaymentProviderCode.MANUAL,
                    null,
                    fixtures.now(),
                ).apply { markPending("AUT123") },
        )

    /** Uma intenção `PIX_TEST` pendente (confirmada sem `endToEndId`, com [settle]), com a validade e a referência. */
    private fun integratedIntent(
        expires: Boolean,
        reference: String?,
        settle: Boolean = false,
    ): PaymentIntent {
        val now = fixtures.now()
        return save(
            PaymentIntent
                .start(
                    PaymentIntentFixtures.PURPOSE,
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of("10.00"),
                    PaymentIntentFixtures.PIX_TEST,
                    null,
                    now,
                    if (expires) now + Duration.ofHours(1) else null,
                ).apply {
                    markPending(reference)
                    if (settle) markSucceeded(reference, now)
                },
        )
    }

    private fun save(intent: PaymentIntent): PaymentIntent =
        checkNotNull(
            transactions.execute {
                intents.add(intent)
                intents.flush()
                intent
            },
        )

    private fun manager(): UserId =
        iam
            .createUserWith(
                TestGrant(
                    PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                    ALL,
                ),
            ).id

    private fun <T> actingAs(
        user: UserId,
        block: () -> T,
    ): T {
        val jwt =
            Jwt
                .withTokenValue("token")
                .header("alg", "none")
                .subject(user.toString())
                .claim("sid", UuidV7.generate().toString())
                .build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
        try {
            return block()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private fun referenceOf(id: UUID): String? =
        jdbc
            .sql("SELECT idempotency_reference FROM payments.provider_request WHERE id = :id")
            .param("id", id)
            .query(String::class.java)
            .optional()
            .orElse(null)

    private fun requestsOf(intent: PaymentIntentId): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.provider_request WHERE payment_intent_id = :intent")
            .param("intent", intent.value)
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
