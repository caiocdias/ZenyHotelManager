package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource

/** Com o TEF desligado (`zeny.payments.tef.enabled=false`), a pré-autorização nova é `422 PAYMENT_TEF_NOT_ENABLED`. */
@IntegrationTest
@TestPropertySource(properties = ["zeny.payments.tef.enabled=false"])
class CardAuthorizationTefDisabledTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `a new authorization is refused with PAYMENT_TEF_NOT_ENABLED and nothing is written`() {
        val before = CardAuthorizationTestSupport(payments, jdbc).authorizationRows()

        shouldThrow<BusinessRuleException> {
            payments.startCardAuthorization(
                CardAuthorizationRequest(
                    PaymentPurpose("test.deposit"),
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(AMOUNT),
                ),
            )
        }.code shouldBe PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED

        CardAuthorizationTestSupport(payments, jdbc).authorizationRows() shouldBe before
    }
}
