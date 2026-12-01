package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * Apoio dos testes do estorno TEF (E25 do M7): a venda e a captura TEF confirmadas pelo reporte do terminal e o que os
 * testes conferem direto no banco (devolução, prazo, cadência, pedido ao provedor, eventos).
 */
class TefRefundTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    private val card = CardPaymentsTestSupport(payments, jdbc)
    private val authorizations = CardAuthorizationTestSupport(payments, jdbc)

    /** Uma venda TEF de [amount], já confirmada pelo reporte aprovado. */
    fun confirmedSale(amount: String = CardPaymentsTestSupport.AMOUNT): PaymentIntentId {
        val intent = card.intent(amount)
        check(payments.reportCardResult(intent, card.approved(amount = amount)) == CardReportOutcome.RECORDED)
        return intent
    }

    /** Uma captura TEF de [amount] sobre uma pré-autorização de [authorized], já confirmada. */
    fun confirmedCapture(
        authorized: String = "500.00",
        amount: String = "300.00",
    ): PaymentIntentId {
        val intent = authorizations.capture(authorizations.authorized(authorized), amount)
        check(payments.reportCardResult(intent, card.approved(amount = amount)) == CardReportOutcome.RECORDED)
        return intent
    }

    fun pendingSale(): PaymentIntentId = card.intent()

    fun refundCount(intent: PaymentIntentId): Int = count("payments.refund", "intent_id", intent.value)

    fun tefRefundCount(intent: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM payments.tef_refund t JOIN payments.refund r ON r.id = t.refund_id " +
                    "WHERE r.intent_id = :intent",
            ).param("intent", intent.value)
            .query(Int::class.java)
            .single()

    fun refundChecks(refundId: UUID): Int = count("payments.refund_check", "refund_id", refundId)

    fun providerRequests(refundId: UUID): Int = count("payments.provider_request", "refund_id", refundId)

    fun status(refundId: UUID): String =
        jdbc
            .sql("SELECT status FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query(String::class.java)
            .single()

    fun failureCode(refundId: UUID): String? =
        jdbc
            .sql("SELECT failure_code FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query(String::class.java)
            .optional()
            .orElse(null)

    fun events(
        type: Class<*>,
        refundId: UUID,
    ): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :refund",
            ).param("type", type.name)
            .param("refund", "%$refundId%")
            .query(Int::class.java)
            .single()

    fun total(amount: String = CardPaymentsTestSupport.AMOUNT): Money = Money.of(amount)

    private fun count(
        table: String,
        column: String,
        value: UUID,
    ): Int =
        jdbc
            .sql("SELECT count(*) FROM $table WHERE $column = :value")
            .param("value", value)
            .query(Int::class.java)
            .single()
}
