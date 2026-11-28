package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.TerminalCheckTestSupport
import com.zeny.hotel.payments.TerminalOperationTestSupport
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.util.UUID

/**
 * Apoio dos testes do pedido de recebimento Smart POS (E22 do M7): pede o recebimento pela API com a order que o
 * `FAKE_PSP` (WireMock) cria (o id escolhido aqui; a referência, o terminal e o valor ecoados do pedido), e monta a
 * order aprovada, pendente ou recusada que a consulta devolve.
 */
class SmartPosReceiptFixtures(
    private val receipts: ReceiptRequestFixtures,
    private val jdbc: JdbcClient,
) {
    private val billing get() = receipts.billing

    /** Um pedido Smart POS: o id dele, a order que o provedor criou e a referência do servidor. */
    data class Requested(
        val id: UUID,
        val intentId: PaymentIntentId,
        val orderId: String,
        val reference: String,
    )

    fun body(
        terminal: Any? = TerminalOperationTestSupport.ALIAS,
        method: String = "CREDIT_CARD",
        mode: String = "SMART_POS",
        expiresInMinutes: Int? = null,
    ): Map<String, Any?> =
        mapOf(
            "method" to method,
            "amount" to ReceiptRequestFixtures.AMOUNT,
            "card" to (mapOf("mode" to mode) + mapOf("terminal" to terminal).filterValues { it != null }),
        ) + mapOf("expiresInMinutes" to expiresInMinutes).filterValues { it != null }

    /** O `POST /v1/orders` seguinte cria a order [orderId], com a referência, o terminal e o valor do pedido. */
    fun stubNextOrder(
        orderId: String = TerminalCheckTestSupport.newOrderId(),
        status: Int = CREATED,
    ): String {
        val body =
            """{"id":"$orderId","type":"point","status":"created",""" +
                """"external_reference":"{{jsonPath request.body '$.external_reference'}}",""" +
                """"total_amount":"{{jsonPath request.body '$.transactions.payments[0].amount'}}",""" +
                """"config":{"point":{"terminal_id":"{{jsonPath request.body '$.config.point.terminal_id'}}"}},""" +
                """"transactions":{"payments":[]}}"""
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(TerminalOperationTestSupport.ORDERS)).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
        return orderId
    }

    fun call(
        folio: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?> = body(),
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/folios/$folio/receipt-requests", auth, body)

    /** Pede, como [operator], o recebimento Smart POS de [ReceiptRequestFixtures.AMOUNT] no `POS-1`. */
    fun request(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        body: Map<String, Any?> = body(),
        createStatus: Int = CREATED,
    ): Requested =
        with(billing) {
            val orderId = stubNextOrder(status = createStatus)
            val response = call(folio, operator.auth, body)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val id = response.expect(CREATED).uuid("id")
            val intent = receipts.intentOf(id)
            Requested(id, PaymentIntentId(intent), orderId, referenceOf(intent))
        }

    fun referenceOf(intent: UUID): String =
        jdbc
            .sql("SELECT provider_reference FROM payments.payment_intent WHERE id = :id")
            .param("id", intent)
            .query(String::class.java)
            .single()

    /** A order do pedido com a [status] e os [payments] (JSON cru), no valor do pedido. */
    fun order(
        requested: Requested,
        status: String,
        vararg payments: String,
    ): String =
        TerminalCheckTestSupport.order(
            requested.orderId,
            requested.reference,
            status,
            *payments,
            amount = ReceiptRequestFixtures.AMOUNT,
        )

    /** Um pagamento aprovado no valor do pedido (com o PAN de teste em `first_digits`, que nunca é lido). */
    fun approvedPayment(id: String = TerminalCheckTestSupport.newPaymentId()): String =
        TerminalCheckTestSupport.payment(id, amount = ReceiptRequestFixtures.AMOUNT)

    /** A consulta da order do pedido responde [body]. */
    fun stubOrder(
        requested: Requested,
        body: String,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("${TerminalOperationTestSupport.ORDERS}/${requested.orderId}")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    /** Quantas consultas da order do pedido o servidor serviu. */
    fun queries(requested: Requested): Int =
        FakePspTestServer.server
            .findAll(getRequestedFor(urlEqualTo("${TerminalOperationTestSupport.ORDERS}/${requested.orderId}")))
            .size

    private companion object {
        const val CREATED = 201
    }
}
