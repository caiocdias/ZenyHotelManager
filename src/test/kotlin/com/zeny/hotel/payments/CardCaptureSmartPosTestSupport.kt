package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.TERMINAL
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.shared.Money
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * Apoio dos testes da captura da pré-autorização Smart POS (E26 do M7): a pré-autorização `AUTHORIZED` pela
 * verificação da E23, a captura pela [PaymentsApi], a order capturada no protocolo do `FAKE_PSP` e as contagens que os
 * testes conferem direto no banco.
 */
class CardCaptureSmartPosTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
    private val checks: TerminalAuthorizationChecks,
) {
    val authorizations = TerminalAuthorizationTestSupport(payments, jdbc)

    /** A pré-autorização aprovada: o id, a order, a referência dela e o id do pagamento no adquirente. */
    data class Authorized(
        val id: CardAuthorizationId,
        val orderId: String,
        val reference: String,
        val paymentId: String,
    )

    /** Uma pré-autorização Smart POS de [total], enviada e aprovada pela verificação. */
    fun authorized(total: String = TOTAL): Authorized {
        val sent = authorizations.sent(amount = total)
        val paymentId = newPaymentId()
        authorizations.stubOrder(
            sent.orderId,
            authorizedOrder(
                sent.reference,
                sent.orderId,
                amount = total,
                payment = authorizedPayment(paymentId, amount = total),
            ),
        )
        checks.check(sent.id) shouldBe TerminalCheckOutcome.Confirmed
        return Authorized(sent.id, sent.orderId, sent.reference, paymentId)
    }

    /** A captura de [amount] da pré-autorização [authorized], iniciada pela [PaymentsApi]. */
    fun capture(
        authorized: Authorized,
        amount: String = CAPTURED,
    ): CardIntentView = payments.startCardCapture(authorized.id, Money.of(amount), CAPTURE_PURPOSE)

    /** A order da pré-autorização [authorized] capturada em [captured], com o pagamento [paymentId]. */
    fun capturedOrder(
        authorized: Authorized,
        captured: String = CAPTURED,
        paymentId: String = authorized.paymentId,
        total: String = TOTAL,
    ): String =
        """{"id":"${authorized.orderId}","type":"point","status":"processed",""" +
            """"external_reference":"${authorized.reference}","total_amount":"$total","capture_mode":"manual",""" +
            """"config":{"point":{"terminal_id":"$TERMINAL"}},"transactions":{"payments":[{"id":"$paymentId",""" +
            """"amount":"$captured","status":"processed","status_detail":"accredited",""" +
            """"authorization_code":"a1b2c3","payment_method":{"id":"master"},""" +
            """"card":{"first_digits":"$TEST_PAN","last_digits":"4321"},""" +
            """"date_approved":"2026-12-01T10:05:00.000Z"}]}}"""

    /** A order da pré-autorização [authorized] ainda autorizada (à espera da captura). */
    fun stillAuthorizedOrder(
        authorized: Authorized,
        total: String = TOTAL,
    ): String =
        authorizedOrder(
            authorized.reference,
            authorized.orderId,
            amount = total,
            payment = authorizedPayment(authorized.paymentId, amount = total),
        )

    /** A captura da order de [authorized] responde [status] e [body]. */
    fun stubCapture(
        authorized: Authorized,
        status: Int,
        body: String = "",
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("$ORDERS/${authorized.orderId}/capture")).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    /** Quantos `POST …/capture` o servidor serviu para a order de [authorized]. */
    fun captures(authorized: Authorized): Int =
        FakePspTestServer.server
            .findAll(postRequestedFor(urlEqualTo("$ORDERS/${authorized.orderId}/capture")))
            .size

    /** Os pedidos `CAPTURE_TERMINAL_AUTHORIZATION` da intenção [intentId]: a situação e a referência. */
    fun captureRequests(intentId: PaymentIntentId): List<Pair<String, String>> =
        jdbc
            .sql(
                "SELECT status, idempotency_reference FROM payments.provider_request " +
                    "WHERE payment_intent_id = :id AND operation = 'CAPTURE_TERMINAL_AUTHORIZATION'",
            ).param("id", intentId.value)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }
            .list()

    /** Quantos pedidos de qualquer operação e quantas intenções existem (para provar que nada foi gravado). */
    fun rows(): Pair<Int, Int> =
        jdbc.sql("SELECT count(*) FROM payments.provider_request").query(Int::class.java).single() to
            jdbc.sql("SELECT count(*) FROM payments.payment_intent").query(Int::class.java).single()

    /** O capturado e o liberado gravados da pré-autorização [id]. */
    fun capturedAndReleased(id: CardAuthorizationId): Pair<Money, Money> =
        jdbc
            .sql("SELECT captured_amount, released_amount FROM payments.card_authorization WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ ->
                Money.of(rs.getBigDecimal(1).toPlainString()) to
                    Money.of(rs.getBigDecimal(2).toPlainString())
            }.single()

    /** Os `PaymentSucceeded` da intenção [id] no outbox, com o valor de cada um. */
    fun succeededAmounts(id: PaymentIntentId): List<String> =
        jdbc
            .sql(
                "SELECT serialized_event FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", PaymentSucceeded::class.java.name)
            .param("intent", "%${id.value}%")
            .query(String::class.java)
            .list()
            .filterNotNull()

    /** As divergências de confirmação da intenção [id], pelo tipo. */
    fun discrepancyKinds(id: PaymentIntentId): List<String> =
        jdbc
            .sql("SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :id ORDER BY observed_at")
            .param("id", id.value)
            .query(String::class.java)
            .list()
            .filterNotNull()

    companion object {
        const val TOTAL = "500.00"
        const val CAPTURED = "300.00"
        val CAPTURE_PURPOSE = PaymentPurpose("test.capture")
    }
}
