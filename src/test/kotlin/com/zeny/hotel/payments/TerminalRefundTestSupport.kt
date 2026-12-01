package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * Apoio dos testes do estorno Smart POS (E24 do M7): a venda Smart POS confirmada pela consulta da order (E18), o
 * reembolso da order no `FAKE_PSP` (`POST /v1/orders/{id}/refund`) e a order com `transactions.refunds[]`, e as
 * leituras da devolução, do pedido `REFUND` e das publicações.
 */
class TerminalRefundTestSupport(
    payments: PaymentsApi,
    private val checks: TerminalOperationChecks,
    private val jdbc: JdbcClient,
    clock: MutableClock,
) {
    val terminals = TerminalCheckTestSupport(payments, jdbc, clock)

    /** Uma venda Smart POS confirmada: a intenção, a referência e a order, com o id do pagamento aprovado. */
    data class Sale(
        val sent: TerminalCheckTestSupport.Sent,
        val paymentId: String,
    ) {
        val intentId: PaymentIntentId get() = sent.intentId
        val orderId: String get() = sent.orderId
    }

    fun confirmedSale(): Sale {
        val sent = terminals.sent()
        val paymentId = TerminalCheckTestSupport.newPaymentId()
        terminals.stubOrder(sent.orderId, order(sent, "processed", paymentId))
        terminals.parkOthers(sent.intentId)
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Confirmed
        return Sale(sent, paymentId)
    }

    /** A order da venda com a [status], o pagamento [paymentId] e os [refunds] (JSON cru) em `transactions.refunds`. */
    fun order(
        sent: TerminalCheckTestSupport.Sent,
        status: String,
        paymentId: String,
        vararg refunds: String,
        paymentStatus: String = "processed",
    ): String =
        """{"id":"${sent.orderId}","type":"point","status":"$status","external_reference":"${sent.reference}",""" +
            """"total_amount":"${TerminalOperationTestSupport.AMOUNT}",""" +
            """"config":{"point":{"terminal_id":"${TerminalOperationTestSupport.TERMINAL}"}},""" +
            """"transactions":{"payments":[${payment(paymentId, paymentStatus)}],""" +
            """"refunds":[${refunds.joinToString(",")}]}}"""

    fun order(
        sale: Sale,
        status: String,
        vararg refunds: String,
        paymentStatus: String = "processed",
    ): String = order(sale.sent, status, sale.paymentId, *refunds, paymentStatus = paymentStatus)

    /** A order da venda já reembolsada pelo [refundId] no adquirente. */
    fun refundedOrder(
        sale: Sale,
        refundId: String = PROVIDER_REFUND_ID,
        amount: String = TerminalOperationTestSupport.AMOUNT,
    ): String = order(sale, "refunded", refund(refundId, "processed", amount), paymentStatus = "refunded")

    /** A consulta da order da venda responde [body]. */
    fun stubOrder(
        sale: Sale,
        body: String,
    ) = terminals.stubOrder(sale.orderId, body)

    fun refundPath(orderId: String) = "$ORDERS/$orderId/refund"

    /** O reembolso da order responde [status] com [body], depois de [delayMs]. */
    fun stubRefund(
        sale: Sale,
        status: Int,
        body: String = "",
        delayMs: Int = 0,
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(refundPath(sale.orderId))).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .withFixedDelay(delayMs),
            ),
        )
    }

    /** As chaves idempotentes dos `POST /v1/orders/{id}/refund` que o servidor serviu, na ordem. */
    fun refundKeys(sale: Sale): List<String> =
        FakePspTestServer.server
            .findAll(postRequestedFor(urlEqualTo(refundPath(sale.orderId))))
            .map { it.getHeader("X-Idempotency-Key") }

    /** A referência (a chave idempotente) da devolução [refundId]. */
    fun reference(refundId: UUID): String =
        jdbc
            .sql("SELECT reference FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query(String::class.java)
            .single()

    data class RequestRow(
        val id: UUID,
        val status: String,
        val remoteRef: String?,
        val inFlight: Boolean,
    )

    fun request(refundId: UUID): RequestRow =
        jdbc
            .sql("SELECT id, status, remote_ref, in_flight FROM payments.provider_request WHERE refund_id = :id")
            .param("id", refundId)
            .query { rs, _ ->
                RequestRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("status"),
                    rs.getString("remote_ref"),
                    rs.getBoolean("in_flight"),
                )
            }.single()

    /** Quantas devoluções a intenção [intentId] tem (qualquer situação). */
    fun refundCount(intentId: PaymentIntentId): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.refund WHERE intent_id = :id")
            .param("id", intentId.value)
            .query(Int::class.java)
            .single()

    /** Quantos pedidos `REFUND` a intenção [intentId] tem. */
    fun refundRequestCount(intentId: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM payments.provider_request WHERE payment_intent_id = :id AND operation = 'REFUND'",
            ).param("id", intentId.value)
            .query(Int::class.java)
            .single()

    /** Segura a intenção [intentId] como se a verificação da order não a entendesse. */
    fun hold(intentId: PaymentIntentId) {
        jdbc
            .sql("UPDATE payments.terminal_operation SET held_reason = 'UNKNOWN_STATE' WHERE intent_id = :id")
            .param("id", intentId.value)
            .update() shouldBe 1
    }

    companion object {
        const val PROVIDER_REFUND_ID = "REF01J9REFUND_01-x"

        /** Um reembolso da order no protocolo do `FAKE_PSP`. */
        fun refund(
            id: String = PROVIDER_REFUND_ID,
            status: String = "in_process",
            amount: String = TerminalOperationTestSupport.AMOUNT,
        ): String = """{"id":"$id","transaction_id":"PAYX","amount":"$amount","status":"$status"}"""
    }
}
