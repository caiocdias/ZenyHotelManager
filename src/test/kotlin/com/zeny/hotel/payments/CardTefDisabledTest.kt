package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.payments.domain.PaymentIntent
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
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * O cartão TEF desligado (`zeny.payments.tef.enabled=false`, D3 da E03 do M7): o pedido novo é recusado com
 * `422 PAYMENT_TEF_NOT_ENABLED` e nada é gravado; a intenção `PENDING` criada antes de o TEF ser desligado segue
 * aceitando o reporte do terminal (RF-PAG-06: o que foi criado segue pelo provedor dele).
 */
@IntegrationTest
@TestPropertySource(properties = ["zeny.payments.tef.enabled=false"])
class CardTefDisabledTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val jdbc: JdbcClient,
) {
    private val support = CardPaymentsTestSupport(payments, jdbc)

    @Test
    fun `a new card intent is refused with PAYMENT_TEF_NOT_ENABLED and nothing is written`() {
        val target = PaymentTarget("test.target", UuidV7.generate())

        shouldThrow<BusinessRuleException> {
            payments.startCardIntent(CardIntentRequest(PaymentPurpose("test.payment"), target, Money.of(AMOUNT)))
        }.code shouldBe PaymentsErrorCodes.PAYMENT_TEF_NOT_ENABLED

        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE target_id = :target")
            .param("target", target.id)
            .query(Int::class.java)
            .single() shouldBe 0
    }

    @Test
    fun `a pending TEF intent created before the switch-off still takes the report`() {
        val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
        val intent =
            PaymentIntent.start(
                PaymentPurpose("test.payment"),
                PaymentTarget("test.target", UuidV7.generate()),
                Money.of(AMOUNT),
                PaymentProviderCode.TEF,
                null,
                now,
                now + Duration.ofMinutes(15),
            )
        intent.markPending(null)
        insert(intent)

        payments.reportCardResult(intent.id, support.approved()) shouldBe CardReportOutcome.RECORDED

        payments.intent(intent.id)?.status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    private fun insert(intent: PaymentIntent) {
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', :target, :amount, 'TEF', 'PENDING', :createdAt, 0,
                    :expiresAt)
                """.trimIndent(),
            ).param("id", intent.id.value)
            .param("target", intent.target.id)
            .param("amount", intent.amount.amount)
            .param("createdAt", intent.createdAt.atOffset(java.time.ZoneOffset.UTC))
            .param("expiresAt", checkNotNull(intent.expiresAt).atOffset(java.time.ZoneOffset.UTC))
            .update()
    }
}
