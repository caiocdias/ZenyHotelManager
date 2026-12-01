package com.zeny.hotel.billing

import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * A migração `V2026_11_30_1200__allow_card_refund_requests` (E24 do M7): o `CHECK` da forma do pedido de reembolso
 * (`refund_request_method_ck`) passa a aceitar o cartão, só alargado (nenhuma linha existente é reescrita).
 */
@IntegrationTest
class CardRefundRequestMigrationTest(
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `the method check of the refund request accepts exactly PIX, CREDIT_CARD and DEBIT_CARD`() {
        val definition =
            jdbc
                .sql(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                        "WHERE conname = 'refund_request_method_ck' AND conrelid = 'billing.refund_request'::regclass",
                ).query(String::class.java)
                .single()

        Regex("'([A-Z_]+)'").findAll(definition).map { it.groupValues[1] }.toList() shouldContainExactlyInAnyOrder
            listOf("PIX", "CREDIT_CARD", "DEBIT_CARD")
    }
}
