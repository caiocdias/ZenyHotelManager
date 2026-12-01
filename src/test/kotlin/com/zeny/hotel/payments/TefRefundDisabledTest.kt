package com.zeny.hotel.payments

import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.time.ZoneOffset

/**
 * O estorno TEF com o TEF desligado (`zeny.payments.tef.enabled=false`, E25 do M7): a venda confirmada antes do
 * desligamento não é estornada (`422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`) e nada é gravado; a intenção não
 * confirmada vem antes na ordem das recusas.
 */
@IntegrationTest
@TestPropertySource(properties = ["zeny.payments.tef.enabled=false"])
class TefRefundDisabledTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = TefRefundTestSupport(payments, jdbc)

    @Test
    fun `a confirmed TEF sale is refused with PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED and nothing is written`() {
        val sale = insertTefIntent("SUCCEEDED")

        shouldThrow<BusinessRuleException> { payments.requestRefund(sale, Money.of("150.00")) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED
        support.refundCount(sale) shouldBe 0
        support.tefRefundCount(sale) shouldBe 0
    }

    @Test
    fun `an unconfirmed TEF intent is refused as not confirmed before the switch is looked at`() {
        val pending = insertTefIntent("PENDING")

        shouldThrow<BusinessRuleException> { payments.requestRefund(pending, Money.of("150.00")) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED
    }

    private fun insertTefIntent(status: String): PaymentIntentId {
        val id =
            PaymentIntentId(
                com.zeny.hotel.shared.UuidV7
                    .generate(),
            )
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, succeeded_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 150.00, 'TEF', :status, :now,
                    CASE WHEN :status = 'SUCCEEDED' THEN :now END, 0, :expires)
                """.trimIndent(),
            ).param("id", id.value)
            .param("status", status)
            .param("now", now)
            .param("expires", now.plusMinutes(15))
            .update()
        return id
    }
}
