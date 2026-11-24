package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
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
class PixChargeHeldTest(
    @Autowired private val charges: PixChargeStore,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired jdbc: JdbcClient,
) {
    private val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    @Test
    fun `held follows the kinds that hold a pending intent`() {
        assertSoftly {
            charges.held(fixtures.pending("10.00").id) shouldBe false
            ConfirmationDiscrepancyKind.entries.forEach { kind ->
                withClue(kind) {
                    val intent = fixtures.pending("10.00")
                    discrepancies.add(
                        ConfirmationDiscrepancy.of(
                            intent.id,
                            kind,
                            Money.of("9.00"),
                            PaymentIntentFixtures.endToEndId(),
                            Instant.now(),
                        ),
                    )
                    charges.held(intent.id) shouldBe (kind in ConfirmationDiscrepancyKind.HOLDING_PENDING)
                }
            }
        }
    }
}
