package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.ConfirmationOutcome
import com.zeny.hotel.payments.application.PaymentConfirmations
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ProviderObservation
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A confirmação posterior de uma intenção (D2 da E01 do M7): idempotente pelo `endToEndId` (uma intenção nunca publica
 * dois `PaymentSucceeded`, nem com duas confirmações simultâneas), a recusa com código estável, a observação que não
 * casa gravada como divergência sem evento e sem exceção, a referência desconhecida sem efeito e o `MANUAL` que repete
 * referência por desenho.
 */
@IntegrationTest
@RecordApplicationEvents
class PaymentConfirmationsTest(
    @Autowired private val confirmations: PaymentConfirmations,
    @Autowired private val payments: PaymentsApi,
    @Autowired store: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired private val jdbc: JdbcClient,
) {
    // Só por campo (ou parâmetro do método de teste), não pelo construtor.
    @Suppress("VarCouldBeVal") // lateinit, injetado pelo Spring
    @Autowired
    private lateinit var events: ApplicationEvents

    private val fixtures = PaymentIntentFixtures(store, transactions, jdbc)

    @Test
    fun `a payment of the same amount confirms the intent once, and the same proof again changes nothing`() {
        val intent = fixtures.pending("100.00")
        val paid = paid("100.00")

        confirm(intent, paid) shouldBe ConfirmationOutcome.Confirmed
        val summary = checkNotNull(payments.intent(intent.id))
        summary.status shouldBe PaymentIntentStatus.SUCCEEDED
        summary.succeededAt shouldBe paid.paidAt
        summary.providerReference shouldBe intent.providerReference
        fixtures.endToEndIdOf(intent) shouldBe paid.endToEndId
        succeededPublications(intent) shouldBe 1
        events.stream(PaymentSucceeded::class.java).map { it.intentId }.toList() shouldContainExactly
            listOf(intent.id.value)

        confirm(intent, paid) shouldBe ConfirmationOutcome.AlreadyConfirmed
        checkNotNull(payments.intent(intent.id)).succeededAt shouldBe paid.paidAt
        succeededPublications(intent) shouldBe 1
        events.stream(PaymentSucceeded::class.java).count() shouldBe 1
        discrepancies(intent) shouldBe emptyList()
        val trail = fixtures.trail(CONFIRM_ACTION, intent.id.value).single()
        trail.entityType shouldBe "payments.payment-intent"
        trail.userId shouldBe null
        checkNotNull(trail.before) shouldContain "\"PENDING\""
        checkNotNull(trail.after) shouldContain "\"SUCCEEDED\""
        trail.after shouldNotContain paid.endToEndId
        trail.after shouldNotContain checkNotNull(intent.providerReference)
    }

    @Test
    fun `two simultaneous confirmations make one transition and publish one PaymentSucceeded`() {
        val intent = fixtures.pending("80.00")
        val paid = paid("80.00")
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            confirm(intent, paid)
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        outcomes shouldContainExactlyInAnyOrder
            listOf(ConfirmationOutcome.Confirmed, ConfirmationOutcome.AlreadyConfirmed)
        checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.SUCCEEDED
        succeededPublications(intent) shouldBe 1
        fixtures.trail(CONFIRM_ACTION, intent.id.value) shouldHaveSize 1
    }

    @Test
    fun `a different amount leaves the intent pending and records a discrepancy, without event`() {
        val intent = fixtures.pending("100.00")
        val paid = paid("99.99")

        confirm(intent, paid) shouldBe ConfirmationOutcome.Discrepancy(ConfirmationDiscrepancyKind.AMOUNT_MISMATCH)

        checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.PENDING
        fixtures.endToEndIdOf(intent) shouldBe null
        discrepancies(intent) shouldBe
            listOf(Triple("AMOUNT_MISMATCH", BigDecimal("99.99"), paid.endToEndId))
        succeededPublications(intent) shouldBe 0
        events.stream(PaymentSucceeded::class.java).count() shouldBe 0
        fixtures.trail(CONFIRM_ACTION, intent.id.value) shouldBe emptyList()
        val trail = discrepancyTrail(intent).single()
        trail.userId shouldBe null
        checkNotNull(trail.after) shouldContain "AMOUNT_MISMATCH"
        trail.after shouldNotContain paid.endToEndId
    }

    @Test
    fun `another proof for a confirmed intent, or a payment after expiry or failure, is a discrepancy`() {
        val confirmedProof = PaymentIntentFixtures.endToEndId()
        val cases =
            listOf(
                fixtures.succeeded("50.00", confirmedProof) to ConfirmationDiscrepancyKind.DIFFERENT_END_TO_END_ID,
                fixtures.expired("50.00") to ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY,
                fixtures.failed("50.00") to ConfirmationDiscrepancyKind.PAID_AFTER_FAILURE,
            )

        cases.forEach { (intent, kind) ->
            val paid = paid("50.00")
            val before = checkNotNull(payments.intent(intent.id))

            confirm(intent, paid) shouldBe ConfirmationOutcome.Discrepancy(kind)

            checkNotNull(payments.intent(intent.id)) shouldBe before
            discrepancies(intent) shouldBe listOf(Triple(kind.name, BigDecimal("50.00"), paid.endToEndId))
            succeededPublications(intent) shouldBe 0
        }
        fixtures.endToEndIdOf(cases.first().first) shouldBe confirmedProof
        events.stream(PaymentSucceeded::class.java).count() shouldBe 0
    }

    @Test
    fun `the payment instant is bounded by the creation of the intent and by now`() {
        val early = fixtures.pending("70.00")
        val beforeCreation =
            ProviderObservation.Paid(
                Money.of("70.00"),
                early.createdAt - Duration.ofHours(1),
                endToEnd(),
            )

        confirm(early, beforeCreation) shouldBe ConfirmationOutcome.Confirmed

        checkNotNull(payments.intent(early.id)).succeededAt shouldBe early.createdAt

        val late = fixtures.pending("70.00")
        val inTheFuture = ProviderObservation.Paid(Money.of("70.00"), fixtures.now() + Duration.ofDays(1), endToEnd())

        confirm(late, inTheFuture) shouldBe ConfirmationOutcome.Confirmed

        val succeededAt = checkNotNull(checkNotNull(payments.intent(late.id)).succeededAt)
        succeededAt shouldBeLessThanOrEqualTo fixtures.now()
        succeededAt shouldBeGreaterThanOrEqualTo late.createdAt
    }

    @Test
    fun `an end-to-end id already used by another intent is a discrepancy and confirms nothing`() {
        val proof = endToEnd()
        val first = fixtures.succeeded("60.00", proof)
        val second = fixtures.pending("60.00")
        val paid = ProviderObservation.Paid(Money.of("60.00"), fixtures.now(), proof)

        confirm(second, paid) shouldBe
            ConfirmationOutcome.Discrepancy(ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)

        checkNotNull(payments.intent(second.id)).status shouldBe PaymentIntentStatus.PENDING
        fixtures.endToEndIdOf(second) shouldBe null
        fixtures.endToEndIdOf(first) shouldBe proof
        discrepancies(second) shouldBe listOf(Triple("DUPLICATE_END_TO_END_ID", BigDecimal("60.00"), proof))
        succeededPublications(second) shouldBe 0
        events.stream(PaymentSucceeded::class.java).count() shouldBe 0
    }

    @Test
    fun `the same mismatching observation seen again records no second row nor trail`() {
        val proof = endToEnd()
        val other = fixtures.succeeded("40.00", proof)
        val cases =
            listOf(
                fixtures.pending("40.00") to ProviderObservation.Paid(Money.of("39.00"), fixtures.now(), endToEnd()),
                fixtures.pending("40.00") to ProviderObservation.Paid(Money.of("40.00"), fixtures.now(), proof),
            )
        val kinds =
            listOf(ConfirmationDiscrepancyKind.AMOUNT_MISMATCH, ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)

        cases.zip(kinds).forEach { (case, kind) ->
            val (intent, paid) = case
            withClue(kind) {
                confirm(intent, paid) shouldBe ConfirmationOutcome.Discrepancy(kind)
                confirm(intent, paid) shouldBe ConfirmationOutcome.Discrepancy(kind)

                discrepancies(intent) shouldHaveSize 1
                discrepancyTrail(intent) shouldHaveSize 1
                checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.PENDING
            }
        }
        fixtures.endToEndIdOf(other) shouldBe proof
    }

    @Test
    fun `the provider refusal fails the intent with its code and publishes PaymentFailed once`() {
        val intent = fixtures.pending("30.00")
        val refusal = ProviderObservation.Failed("PROVIDER_REJECTED")

        confirm(intent, refusal) shouldBe ConfirmationOutcome.Failed
        checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.FAILED
        failureCodeOf(intent) shouldBe "PROVIDER_REJECTED"

        confirm(intent, ProviderObservation.Failed("OTHER_CODE")) shouldBe
            ConfirmationOutcome.Unchanged(PaymentIntentStatus.FAILED)
        failureCodeOf(intent) shouldBe "PROVIDER_REJECTED"
        val trail = fixtures.trail(CONFIRM_ACTION, intent.id.value).single()
        checkNotNull(trail.after) shouldContain "\"FAILED\""
        events.stream(PaymentFailed::class.java).toList() shouldContainExactly
            listOf(
                PaymentFailed(
                    intent.id.value,
                    intent.purpose.value,
                    intent.target.type,
                    intent.target.id,
                    "PROVIDER_REJECTED",
                ),
            )
        shouldThrow<IllegalArgumentException> { ProviderObservation.Failed("Saldo insuficiente") }
    }

    @Test
    fun `a refusal of a confirmed intent is recorded once as a discrepancy and the intent stays confirmed`() {
        val proof = endToEnd()
        val intent = fixtures.succeeded("35.00", proof)
        val before = checkNotNull(payments.intent(intent.id))
        val refusal = ProviderObservation.Failed("CHARGE_REMOVED_BY_PROVIDER")

        confirm(intent, refusal) shouldBe
            ConfirmationOutcome.Discrepancy(ConfirmationDiscrepancyKind.FAILED_AFTER_SUCCESS)
        confirm(intent, ProviderObservation.Failed("OTHER_CODE")) shouldBe
            ConfirmationOutcome.Discrepancy(ConfirmationDiscrepancyKind.FAILED_AFTER_SUCCESS)

        checkNotNull(payments.intent(intent.id)) shouldBe before
        discrepancies(intent) shouldBe listOf(Triple("FAILED_AFTER_SUCCESS", BigDecimal("35.00"), proof))
        discrepancyTrail(intent) shouldHaveSize 1
        events.stream(PaymentFailed::class.java).count() shouldBe 0
        // A recusa de uma intenção vencida ou recusada segue sem rastro: ela também não foi paga.
        listOf(fixtures.expired("35.00"), fixtures.failed("35.00")).forEach {
            confirm(it, refusal) shouldBe ConfirmationOutcome.Unchanged(checkNotNull(payments.intent(it.id)).status)
            discrepancies(it) shouldBe emptyList()
        }
    }

    @Test
    fun `a still pending observation changes nothing and an unknown reference records nothing`() {
        val intent = fixtures.pending("20.00")
        val discrepanciesBefore = allDiscrepancies()
        val trailBefore = fixtures.trail(CONFIRM_ACTION).size

        confirm(intent, ProviderObservation.StillPending) shouldBe
            ConfirmationOutcome.Unchanged(PaymentIntentStatus.PENDING)
        checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.PENDING

        confirmations.confirm(PaymentIntentFixtures.PIX_TEST, "unknownreference", paid("20.00")) shouldBe
            ConfirmationOutcome.Unknown
        confirmations
            .confirm(PaymentProviderCode("OTHER_PSP"), checkNotNull(intent.providerReference), paid("20.00"))
            .shouldBe(ConfirmationOutcome.Unknown)
        checkNotNull(payments.intent(intent.id)).status shouldBe PaymentIntentStatus.PENDING
        allDiscrepancies() shouldBe discrepanciesBefore
        fixtures.trail(CONFIRM_ACTION).size shouldBe trailBefore
        events.stream(PaymentSucceeded::class.java).count() shouldBe 0
        events.stream(PaymentFailed::class.java).count() shouldBe 0
    }

    @Test
    fun `a paid observation needs a positive amount and an end-to-end id in the BCB pattern`() {
        shouldThrow<IllegalArgumentException> { ProviderObservation.Paid(Money.ZERO, fixtures.now(), endToEnd()) }
        shouldThrow<IllegalArgumentException> { ProviderObservation.Paid(Money.of("1.00"), fixtures.now(), "E1") }
        shouldThrow<IllegalArgumentException> {
            confirmations.confirm(PaymentProviderCode.MANUAL, "AUT123", paid("1.00"))
        }
    }

    @Test
    fun `the manual provider still repeats a reference, as in partial captures and receipts with one authorization`() {
        val target = PaymentTarget("test.target", UuidV7.generate())
        val first =
            payments.start(
                NewPaymentIntent(
                    PaymentPurpose("test.capture"),
                    target,
                    Money.of("40.00"),
                    PaymentProviderCode.MANUAL,
                    "AUT123",
                ),
            )
        val second =
            payments.start(
                NewPaymentIntent(
                    PaymentPurpose("test.capture"),
                    target,
                    Money.of("60.00"),
                    PaymentProviderCode.MANUAL,
                    "AUT123",
                ),
            )

        first.id shouldNotBe second.id
        listOf(first, second).forEach {
            it.status shouldBe PaymentIntentStatus.SUCCEEDED
            it.providerReference shouldBe "AUT123"
            it.expiresAt shouldBe null
            it.refundedAmount shouldBe Money.ZERO
        }
    }

    private fun confirm(
        intent: PaymentIntent,
        observation: ProviderObservation,
    ) = confirmations.confirm(intent.provider, checkNotNull(intent.providerReference), observation)

    private fun paid(amount: String) =
        // Depois da criação da intenção: o instante do pagamento é limitado a [criação, agora] (D8 da E02 do M7).
        ProviderObservation.Paid(Money.of(amount), fixtures.now(), endToEnd())

    private fun endToEnd() = PaymentIntentFixtures.endToEndId()

    private fun succeededPublications(intent: PaymentIntent): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", PaymentSucceeded::class.java.name)
            .param("intent", "%${intent.id}%")
            .query(Int::class.java)
            .single()

    private fun discrepancies(intent: PaymentIntent): List<Triple<String, BigDecimal, String>> =
        jdbc
            .sql(
                "SELECT kind, observed_amount, observed_end_to_end_id FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :intent ORDER BY observed_at, id",
            ).param("intent", intent.id.value)
            .query { rs, _ -> Triple(rs.getString(1), rs.getBigDecimal(2), rs.getString(3)) }
            .list()

    /** As entradas da trilha das divergências gravadas para a intenção (o retrato leva o id dela). */
    private fun discrepancyTrail(intent: PaymentIntent) =
        fixtures
            .trail(CONFIRM_ACTION)
            .filter { it.entityType == "payments.confirmation-discrepancy" }
            .filter { it.after.orEmpty().contains(intent.id.value.toString()) }

    private fun allDiscrepancies(): Int =
        jdbc.sql("SELECT count(*) FROM payments.confirmation_discrepancy").query(Int::class.java).single()

    private fun failureCodeOf(intent: PaymentIntent): String? =
        jdbc
            .sql("SELECT failure_reason FROM payments.payment_intent WHERE id = :id")
            .param("id", intent.id.value)
            .query(String::class.java)
            .single()

    private companion object {
        const val TIMEOUT_SECONDS = 30L
        const val CONFIRM_ACTION = "payments.payment-intent.confirm"
    }
}
