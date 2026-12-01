package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Apoio dos testes do reporte do estorno TEF (E25 do M7): o estorno pedido de uma venda TEF confirmada, o reporte do
 * terminal e o que os testes conferem direto no banco (reportes gravados, divergências, trilha).
 */
class TefRefundReportTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    val refunds = TefRefundTestSupport(payments, jdbc)
    val terminal = CardPaymentsTestSupport(payments, jdbc)

    /** O estorno TEF pedido (`REQUESTED`) do total de uma venda TEF confirmada de [amount]. */
    fun requested(amount: String = AMOUNT): RefundView =
        payments.requestRefund(refunds.confirmedSale(amount), Money.of(amount))

    /** Os `outcome` dos reportes gravados para a devolução [refundId], do mais antigo ao mais novo. */
    fun outcomes(refundId: UUID): List<String> =
        jdbc
            .sql("SELECT outcome FROM payments.tef_refund_report WHERE refund_id = :refund ORDER BY reported_at, id")
            .param("refund", refundId)
            .query(String::class.java)
            .list()
            .filterNotNull()

    /** Quantos reportes de estorno têm o terminal e o NSU. */
    fun rowsWithPair(
        terminalId: String,
        nsu: String,
    ): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.tef_refund_report WHERE terminal_id = :terminal AND nsu = :nsu")
            .param("terminal", terminalId)
            .param("nsu", nsu)
            .query(Int::class.java)
            .single()

    /** Quantas divergências do [kind] a devolução [refundId] tem. */
    fun discrepancies(
        refundId: UUID,
        kind: String = "REFUNDED_AFTER_FAILURE",
    ): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.confirmation_discrepancy WHERE refund_id = :refund AND kind = :kind")
            .param("refund", refundId)
            .param("kind", kind)
            .query(Int::class.java)
            .single()

    /** As entradas da trilha do reporte do estorno [refundId]: a ação e o tipo da entidade, uma por linha gravada. */
    fun reportTrail(refundId: UUID): List<String> =
        jdbc
            .sql(
                "SELECT concat(a.action, ' ', a.entity_type) FROM audit.audit_entry a " +
                    "JOIN payments.tef_refund_report r ON CAST(r.id AS text) = CAST(a.entity_id AS text) " +
                    "WHERE r.refund_id = :refund ORDER BY a.occurred_at, a.id",
            ).param("refund", refundId)
            .query(String::class.java)
            .list()
            .filterNotNull()

    /** Quantos eventos do [type] o outbox tem para a devolução [refundId]. */
    fun events(
        type: Class<*>,
        refundId: UUID,
    ): Int = refunds.events(type, refundId)

    /**
     * Uma devolução que não é estorno TEF: a de um Pix confirmado (`FAKE_PSP`, com `endToEndId`), gravada direto no
     * banco, sem `payments.tef_refund`.
     */
    fun pixRefund(): UUID {
        val intent = UuidV7.generate()
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, succeeded_at, version, expires_at, end_to_end_id)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 150.00, 'FAKE_PSP', 'SUCCEEDED', :now,
                    :now, 0, :expires, :e2e)
                """.trimIndent(),
            ).param("id", intent)
            .param("now", now)
            .param("expires", now.plusMinutes(15))
            .param("e2e", "E12345678202612011200${terminal.newNsu().take(E2E_SUFFIX)}")
            .update()
        val refund = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, 150.00, :reference, 'REQUESTED', :now, 0)
                """.trimIndent(),
            ).param("id", refund)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .param("now", now)
            .update()
        return refund
    }

    private companion object {
        const val E2E_SUFFIX = 11
    }
}
