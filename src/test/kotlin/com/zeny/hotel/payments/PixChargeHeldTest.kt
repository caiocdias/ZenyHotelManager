package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * `PixChargeStore.held` (E15 do M7) segue [ConfirmationDiscrepancyKind.HOLDING_PENDING]: cada tipo da lista segura a
 * intenção, um tipo fora dela não, e a intenção sem divergência não está segurada.
 */
@IntegrationTest
@Suppress("LongParameterList") // os beans das divergências, das intenções e do cartão
class PixChargeHeldTest(
    @Autowired private val charges: PixChargeStore,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)
    private val cards = CardPaymentsTestSupport(payments, jdbc)

    @Test
    fun `held follows the kinds that hold a pending intent`() {
        assertSoftly {
            charges.held(fixtures.pending("10.00").id) shouldBe false
            ConfirmationDiscrepancyKind.entries.forEach { kind ->
                withClue(kind) {
                    // Os tipos de devolução exigem uma devolução da intenção (D3 da E16), e ela só existe confirmada.
                    if (kind in ConfirmationDiscrepancyKind.OF_CARD) {
                        // O de cartão nasce do segundo aprovado de uma intenção TEF; não segura pendente.
                        val card = cards.intent()
                        payments.reportCardResult(card, cards.approved()) shouldBe CardReportOutcome.RECORDED
                        payments.reportCardResult(card, cards.approved()) shouldBe CardReportOutcome.DISCREPANCY
                        charges.held(card) shouldBe false
                        return@withClue
                    }
                    val ofRefund = kind in ConfirmationDiscrepancyKind.OF_REFUND
                    val intent = if (ofRefund) fixtures.succeeded("10.00") else fixtures.pending("10.00")
                    val refundId = if (ofRefund) refunds.request(intent.id, Money.of("9.00")).id else null
                    discrepancies.add(
                        ConfirmationDiscrepancy.of(
                            intent.id,
                            kind,
                            Money.of("9.00"),
                            PaymentIntentFixtures.endToEndId(),
                            Instant.now(),
                            refundId,
                        ),
                    )
                    charges.held(intent.id) shouldBe (kind in ConfirmationDiscrepancyKind.HOLDING_PENDING)
                }
            }
        }
    }
}
