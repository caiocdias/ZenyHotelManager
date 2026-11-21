package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentIntentTransitionException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * O ciclo de vida da intenção (D1 da E01 do M7): `PENDING → SUCCEEDED | FAILED | EXPIRED`, nenhuma saída de um estado
 * final, a expiração só depois da validade escolhida por quem cria a intenção e o motivo de falha só como código
 * estável. Domínio puro, sem Spring.
 */
class PaymentIntentLifecycleTest {
    private val now = Instant.parse("2026-11-21T15:00:00Z")
    private val validity = Duration.ofMinutes(30)
    private val pix = PaymentProviderCode("PIX_TEST")

    @Test
    fun `a pending intent succeeds, fails or expires`() {
        val succeeded = pending()
        succeeded.markSucceeded("txid1", now, END_TO_END_ID) shouldBe true
        succeeded.status shouldBe PaymentIntentStatus.SUCCEEDED
        succeeded.endToEndId shouldBe END_TO_END_ID
        succeeded.succeededAt shouldBe now

        val failed = pending()
        failed.markFailed("PROVIDER_REJECTED", now) shouldBe true
        failed.status shouldBe PaymentIntentStatus.FAILED
        failed.failureCode shouldBe "PROVIDER_REJECTED"
        failed.failedAt shouldBe now

        val expired = pending()
        expired.expire(now + validity) shouldBe true
        expired.status shouldBe PaymentIntentStatus.EXPIRED
        expired.expiredAt shouldBe now + validity

        val stillPending = pending()
        stillPending.markPending("othertxid")
        stillPending.status shouldBe PaymentIntentStatus.PENDING
        stillPending.providerReference shouldBe "othertxid"
    }

    @Test
    fun `repeating the same final state changes nothing`() {
        pending().apply { markSucceeded(null, now) }.markSucceeded(null, now) shouldBe false
        pending().apply { markFailed("PROVIDER_REJECTED", now) }.markFailed("OTHER_CODE", now) shouldBe false
        val expired = pending().apply { expire(now + validity) }
        expired.expire(now + validity + validity) shouldBe false
        expired.expiredAt shouldBe now + validity
    }

    @Test
    fun `no transition leaves a final state`() {
        val finals: List<Pair<PaymentIntentStatus, () -> PaymentIntent>> =
            listOf(
                PaymentIntentStatus.SUCCEEDED to { pending().apply { markSucceeded("txid1", now, END_TO_END_ID) } },
                PaymentIntentStatus.FAILED to { pending().apply { markFailed("PROVIDER_REJECTED", now) } },
                PaymentIntentStatus.EXPIRED to { pending().apply { expire(now + validity) } },
            )
        val moves: List<Pair<PaymentIntentStatus, (PaymentIntent) -> Unit>> =
            listOf(
                PaymentIntentStatus.SUCCEEDED to { it.markSucceeded("txid1", now + validity, END_TO_END_ID) },
                PaymentIntentStatus.FAILED to { it.markFailed("PROVIDER_REJECTED", now + validity) },
                PaymentIntentStatus.EXPIRED to { it.expire(now + validity + validity) },
                PaymentIntentStatus.PENDING to { it.markPending("othertxid") },
            )

        val tried =
            finals.flatMap { (from, create) ->
                moves.filter { (to, _) -> to != from }.map { (to, move) ->
                    withClue("$from -> $to") {
                        val intent = create()
                        val error = shouldThrow<PaymentIntentTransitionException> { move(intent) }
                        error.code shouldBe PaymentsErrorCodes.PAYMENT_INTENT_INVALID_TRANSITION
                        intent.status shouldBe from
                    }
                }
            }
        tried shouldHaveSize 9
    }

    @Test
    fun `an intent expires only at or after its validity and only when it has one`() {
        val intent = pending()
        shouldThrow<PaymentIntentTransitionException> { intent.expire(now + validity - Duration.ofNanos(1_000)) }
            .code shouldBe PaymentsErrorCodes.PAYMENT_INTENT_INVALID_TRANSITION
        intent.status shouldBe PaymentIntentStatus.PENDING
        intent.expiresAt shouldBe now + validity

        val withoutValidity = PaymentIntent.start(PURPOSE, target(), Money.of("10.00"), pix, null, now)
        shouldThrow<PaymentIntentTransitionException> { withoutValidity.expire(now + validity) }
        withoutValidity.status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `the validity comes from whoever creates the intent, never on the manual provider, and after now`() {
        assertSoftly {
            listOf(now, now - validity).forEach { expiresAt ->
                withClue(expiresAt) {
                    shouldThrow<InvalidInputException> {
                        PaymentIntent.start(PURPOSE, target(), Money.of("10.00"), pix, null, now, expiresAt)
                    }.code shouldBe PaymentsErrorCodes.PAYMENT_INTENT_INVALID
                }
            }
            shouldThrow<InvalidInputException> {
                PaymentIntent.start(
                    PURPOSE,
                    target(),
                    Money.of("10.00"),
                    PaymentProviderCode.MANUAL,
                    null,
                    now,
                    now + validity,
                )
            }.code shouldBe PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        }
    }

    @Test
    fun `a failure is persisted only as a stable code`() {
        listOf("Saldo insuficiente", "provider_rejected", "", "A".repeat(41), "1CODE").forEach { code ->
            withClue(code) {
                val intent = pending()
                shouldThrow<IllegalArgumentException> { intent.markFailed(code, now) }
                intent.status shouldBe PaymentIntentStatus.PENDING
            }
        }
        pending().markFailed("A".repeat(40), now) shouldBe true
    }

    @Test
    fun `an end-to-end id follows the BCB pattern and is never stored outside a confirmation`() {
        PaymentIdentifiers.isEndToEndId(END_TO_END_ID) shouldBe true
        listOf(
            "",
            "e12345678202611211500abcdefghijk",
            "E1234567820261121150abcdefghijk",
            "E12345678202611211500abcdefghij!",
            "E12345678202611211500abcdefghijkl",
            "${END_TO_END_ID}\n",
        ).forEach { PaymentIdentifiers.isEndToEndId(it) shouldBe false }
        shouldThrow<IllegalArgumentException> { pending().markSucceeded("txid1", now, "E123") }
    }

    @Test
    fun `server references are 32 lowercase letters that fit the provider reference rule`() {
        val references = (1..50).map { PaymentIdentifiers.newServerReference() }
        references.forEach {
            it shouldMatch Regex("^[a-z]{32}$")
            PaymentIntent.reference(it) shouldBe it
        }
        references.toSet() shouldHaveSize references.size
    }

    private fun pending(): PaymentIntent =
        PaymentIntent
            .start(PURPOSE, target(), Money.of("10.00"), pix, null, now, now + validity)
            .apply { markPending("txid1") }

    private fun target() = PaymentTarget("test.target", UuidV7.generate())

    private companion object {
        val PURPOSE = PaymentPurpose("test.payment")
        const val END_TO_END_ID = "E12345678202611211500abcdefghijk"
    }
}
