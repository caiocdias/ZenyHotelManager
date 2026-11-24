package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundObservation
import com.zeny.hotel.payments.application.RefundOutcome
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

/**
 * A observação do provedor sobre uma devolução (D2 e D3 da E16 do M7), por `PaymentRefunds.apply`: `Refunded` confirma
 * a pedida e publica [PaymentRefunded] com o instante e o total devolvido; `NotDone` a recusa com o código, publica
 * [PaymentRefundFailed] e devolve o valor ao disponível; a mesma observação de novo não muda nada; a observação
 * contrária a uma devolução já em estado final vira uma divergência da devolução, uma por devolução e tipo, sem
 * exceção, sem evento e sem mudar a devolução. O `fail` publica [PaymentRefundFailed] uma vez.
 */
@IntegrationTest
@RecordApplicationEvents
class PaymentRefundApplyTest(
    @Autowired private val refunds: PaymentRefunds,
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
    fun `Refunded on a requested refund confirms it and publishes PaymentRefunded with the instant and the total`() {
        val intent = fixtures.succeeded("100.00")
        val first = refunds.request(intent.id, Money.of("30.00"))
        refunds.confirm(first.id, fixtures.now())
        val refund = refunds.request(intent.id, Money.of("20.00"))
        val at = fixtures.now()

        refunds.apply(refund.id, RefundObservation.Refunded, at) shouldBe RefundOutcome.Confirmed

        statusOf(refund.id) shouldBe PaymentRefundStatus.SUCCEEDED
        refundedEvents(refund.id) shouldContainExactly
            listOf(
                PaymentRefunded(
                    intent.id.value,
                    refund.id,
                    intent.purpose.value,
                    intent.target.type,
                    intent.target.id,
                    Money.of("20.00"),
                    Money.of("50.00"),
                    at,
                ),
            )
        checkNotNull(payments.intent(intent.id)).refundedAmount shouldBe Money.of("50.00")
        fixtures.trail(APPLY, refund.id) shouldHaveSize 1
    }

    @Test
    fun `NotDone fails the refund with the code, publishes PaymentRefundFailed and frees the amount`() {
        val intent = fixtures.succeeded("50.00")
        val refund = refunds.request(intent.id, Money.of("50.00"))
        val at = fixtures.now()

        refunds.apply(refund.id, RefundObservation.NotDone(NOT_DONE), at) shouldBe RefundOutcome.Failed

        statusOf(refund.id) shouldBe PaymentRefundStatus.FAILED
        failureCodeOf(refund.id) shouldBe NOT_DONE
        failedEvents(refund.id) shouldContainExactly listOf(failedEvent(intent, refund, NOT_DONE, at))
        refundedEvents(refund.id).shouldBeEmpty()
        refunds.request(intent.id, Money.of("50.00")).status shouldBe PaymentRefundStatus.REQUESTED
        fixtures.trail(APPLY, refund.id) shouldHaveSize 1
    }

    @Test
    fun `NotDone with a code outside the stable format is refused before anything`() {
        shouldThrow<IllegalArgumentException> { RefundObservation.NotDone("Recusado pelo banco") }
    }

    @Test
    fun `the same observation again is Unchanged, with no event nor trail entry`() {
        val intent = fixtures.succeeded("100.00")
        val confirmed = refunds.request(intent.id, Money.of("10.00"))
        val failed = refunds.request(intent.id, Money.of("20.00"))
        refunds.apply(confirmed.id, RefundObservation.Refunded, fixtures.now())
        refunds.apply(failed.id, RefundObservation.NotDone(NOT_DONE), fixtures.now())

        refunds.apply(confirmed.id, RefundObservation.Refunded, fixtures.now() + Duration.ofMinutes(1)) shouldBe
            RefundOutcome.Unchanged(PaymentRefundStatus.SUCCEEDED)
        refunds.apply(failed.id, RefundObservation.NotDone("OTHER_CODE"), fixtures.now()) shouldBe
            RefundOutcome.Unchanged(PaymentRefundStatus.FAILED)

        refundedEvents(confirmed.id) shouldHaveSize 1
        failedEvents(failed.id) shouldHaveSize 1
        failureCodeOf(failed.id) shouldBe NOT_DONE
        fixtures.trail(APPLY, confirmed.id) shouldHaveSize 1
        fixtures.trail(APPLY, failed.id) shouldHaveSize 1
        discrepanciesOf(intent).shouldBeEmpty()
    }

    @Test
    fun `an observation contrary to a final refund is one discrepancy of the refund, and nothing else changes`() {
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val intent = fixtures.succeeded("100.00", endToEndId)
        val failed = refunds.request(intent.id, Money.of("30.00"))
        val confirmed = refunds.request(intent.id, Money.of("40.00"))
        refunds.apply(failed.id, RefundObservation.NotDone(NOT_DONE), fixtures.now())
        refunds.apply(confirmed.id, RefundObservation.Refunded, fixtures.now())
        val publishedBefore = events.stream().count()

        repeat(2) {
            refunds.apply(failed.id, RefundObservation.Refunded, fixtures.now()) shouldBe
                RefundOutcome.Discrepancy(ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)
            refunds.apply(confirmed.id, RefundObservation.NotDone(NOT_DONE), fixtures.now()) shouldBe
                RefundOutcome.Discrepancy(ConfirmationDiscrepancyKind.NOT_DONE_AFTER_SUCCESS)
        }

        statusOf(failed.id) shouldBe PaymentRefundStatus.FAILED
        statusOf(confirmed.id) shouldBe PaymentRefundStatus.SUCCEEDED
        events.stream().count() shouldBe publishedBefore
        checkNotNull(payments.intent(intent.id)).refundedAmount shouldBe Money.of("40.00")
        discrepanciesOf(intent) shouldContainExactlyInAnyOrder
            listOf(
                DiscrepancyRow(failed.id, "REFUNDED_AFTER_FAILURE", BigDecimal("30.00"), endToEndId),
                DiscrepancyRow(confirmed.id, "NOT_DONE_AFTER_SUCCESS", BigDecimal("40.00"), endToEndId),
            )
        // A devolução não mudou (nenhuma entrada nova dela); cada divergência entrou na trilha uma vez.
        listOf(failed, confirmed).forEach { refund ->
            fixtures.trail(APPLY, refund.id) shouldHaveSize 1
            val discrepancyEntries =
                fixtures.trail(APPLY).filter { it.entityType == DISCREPANCY && "${it.after}".contains("${refund.id}") }
            discrepancyEntries shouldHaveSize 1
        }
    }

    @Test
    fun `two refunds of one intent each have their own discrepancy of the same kind`() {
        val intent = fixtures.succeeded("100.00")
        val first = refunds.request(intent.id, Money.of("10.00"))
        val second = refunds.request(intent.id, Money.of("10.00"))
        listOf(first, second).forEach { refunds.apply(it.id, RefundObservation.NotDone(NOT_DONE), fixtures.now()) }

        listOf(first, second).forEach { refund ->
            refunds.apply(refund.id, RefundObservation.Refunded, fixtures.now()) shouldBe
                RefundOutcome.Discrepancy(ConfirmationDiscrepancyKind.REFUNDED_AFTER_FAILURE)
        }

        discrepanciesOf(intent).map { it.refundId } shouldContainExactlyInAnyOrder listOf(first.id, second.id)
    }

    @Test
    fun `fail publishes PaymentRefundFailed once, with the instant`() {
        val intent = fixtures.succeeded("50.00")
        val refund = refunds.request(intent.id, Money.of("15.00"))
        val at = fixtures.now()

        refunds.fail(refund.id, "PROVIDER_REJECTED", at)
        refunds.fail(refund.id, "PROVIDER_REJECTED", at + Duration.ofMinutes(1))

        failedEvents(refund.id) shouldContainExactly listOf(failedEvent(intent, refund, "PROVIDER_REJECTED", at))
    }

    private fun failedEvent(
        intent: PaymentIntent,
        refund: PaymentRefund,
        code: String,
        at: java.time.Instant,
    ) = PaymentRefundFailed(
        intent.id.value,
        refund.id,
        intent.purpose.value,
        intent.target.type,
        intent.target.id,
        refund.amount,
        code,
        at,
    )

    private fun refundedEvents(refundId: UUID): List<PaymentRefunded> =
        events.stream(PaymentRefunded::class.java).filter { it.refundId == refundId }.toList()

    private fun failedEvents(refundId: UUID): List<PaymentRefundFailed> =
        events.stream(PaymentRefundFailed::class.java).filter { it.refundId == refundId }.toList()

    private fun statusOf(refundId: UUID): PaymentRefundStatus =
        jdbc
            .sql("SELECT status FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query { rs, _ -> PaymentRefundStatus.valueOf(rs.getString(1)) }
            .single()

    private fun failureCodeOf(refundId: UUID): String? =
        jdbc
            .sql("SELECT failure_code FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query(String::class.java)
            .single()

    /** Uma divergência gravada: a devolução, o tipo, o valor e o `endToEndId` observados. */
    private data class DiscrepancyRow(
        val refundId: UUID?,
        val kind: String,
        val amount: BigDecimal,
        val endToEndId: String,
    )

    private fun discrepanciesOf(intent: PaymentIntent): List<DiscrepancyRow> =
        jdbc
            .sql(
                "SELECT refund_id, kind, observed_amount, observed_end_to_end_id " +
                    "FROM payments.confirmation_discrepancy WHERE intent_id = :intent",
            ).param("intent", intent.id.value)
            .query { rs, _ ->
                DiscrepancyRow(
                    rs.getObject("refund_id", UUID::class.java),
                    rs.getString("kind"),
                    rs.getBigDecimal("observed_amount"),
                    rs.getString("observed_end_to_end_id"),
                )
            }.list()

    private companion object {
        const val APPLY = "payments.refund.apply"
        const val DISCREPANCY = "payments.confirmation-discrepancy"
        const val NOT_DONE = "PROVIDER_NOT_DONE"
    }
}
