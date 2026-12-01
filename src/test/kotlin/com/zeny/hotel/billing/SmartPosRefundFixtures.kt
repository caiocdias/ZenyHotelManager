package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.TerminalCheckTestSupport
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.infrastructure.TerminalChecksJob
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Apoio dos testes do estorno de cartão Smart POS pela conta (E24 do M7): uma conta com um recebimento Smart POS de
 * [ReceiptRequestFixtures.AMOUNT] confirmado pela consulta da order (o job do `payments`), e o reembolso da order e a
 * order reembolsada no `FAKE_PSP` (WireMock).
 */
class SmartPosRefundFixtures(
    private val receipts: ReceiptRequestFixtures,
    private val smartPos: SmartPosReceiptFixtures,
    private val job: TerminalChecksJob,
    private val jdbc: JdbcClient,
) {
    /** O recebimento Smart POS confirmado: a conta, o recebimento da conta, o pedido da order e o id do pagamento. */
    data class Paid(
        val folio: UUID,
        val payment: UUID,
        val requested: SmartPosReceiptFixtures.Requested,
        val providerPaymentId: String,
    )

    fun paid(): Paid =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val requested = smartPos.request(folio, cashier)
            val providerPaymentId = TerminalCheckTestSupport.newPaymentId()
            smartPos.stubOrder(
                requested,
                smartPos.order(requested, "processed", smartPos.approvedPayment(providerPaymentId)),
            )
            jdbc
                .sql("UPDATE payments.terminal_operation SET next_check_at = :at WHERE intent_id = :id")
                .param("at", Timestamp.from(Instant.EPOCH))
                .param("id", requested.intentId.value)
                .update() shouldBe 1
            job.run()
            awaitListener(requested.intentId.value) shouldBe "COMPLETED"
            Paid(folio, paymentsOf(folio).single().id, requested, providerPaymentId)
        }

    /** A order depois do estorno: `refunded`, com o pagamento reembolsado e o reembolso [refundId] processado. */
    fun refundedOrder(
        paid: Paid,
        refundId: String = PROVIDER_REFUND_ID,
    ): String {
        val amount = ReceiptRequestFixtures.AMOUNT
        val payment = TerminalCheckTestSupport.payment(paid.providerPaymentId, "refunded", amount)
        return """{"id":"${paid.requested.orderId}","type":"point","status":"refunded",""" +
            """"external_reference":"${paid.requested.reference}","total_amount":"$amount",""" +
            """"config":{"point":{"terminal_id":"${TerminalOperationTestSupport.TERMINAL}"}},""" +
            """"transactions":{"payments":[$payment],""" +
            """"refunds":[{"id":"$refundId","transaction_id":"PAYX","amount":"$amount","status":"processed"}]}}"""
    }

    fun refundPath(paid: Paid) = "${TerminalOperationTestSupport.ORDERS}/${paid.requested.orderId}/refund"

    /** O `POST` de reembolso da order responde [status] com [body]. */
    fun stubRefund(
        paid: Paid,
        status: Int,
        body: String = "",
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(refundPath(paid))).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    /** Quantos `POST` de reembolso da order o servidor serviu. */
    fun refundPosts(paid: Paid): Int =
        FakePspTestServer.server.findAll(postRequestedFor(urlEqualTo(refundPath(paid)))).size

    companion object {
        const val PROVIDER_REFUND_ID = "REF01J9REFUND_01-x"
    }
}
