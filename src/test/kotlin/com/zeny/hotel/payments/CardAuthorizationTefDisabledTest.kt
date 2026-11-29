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

    @Test
    fun `a capture of an existing authorization is refused with PAYMENT_TEF_NOT_ENABLED after the unknown one`() {
        shouldThrow<IllegalArgumentException> {
            payments.startCardCapture(CardAuthorizationId.new(), Money.of("0.00"), PaymentPurpose("test.capture"))
        }
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, nsu, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 500.00, 'TEF', 'AUTHORIZED',
                    now() + interval '15 minutes', now() + interval '7 days', 'T1', 'NSUDISABLED1', now(), now(), 1)
                """.trimIndent(),
            ).param("id", id)
            .update()

        shouldThrow<BusinessRuleException> {
            payments.startCardCapture(CardAuthorizationId(id), Money.of("0.00"), PaymentPurpose("test.capture"))
        }.code shouldBe PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED

        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE card_authorization_id = :id")
            .param("id", id)
            .query(Int::class.java)
            .single() shouldBe 0
    }
}
