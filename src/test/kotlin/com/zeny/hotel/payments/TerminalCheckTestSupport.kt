package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Apoio dos testes da verificação da operação de terminal pela consulta (D5 a D8 da E18 do M7): a intenção Smart POS
 * enviada ao `FAKE_PSP` (WireMock) com um id de order único, a consulta da order (`GET /v1/orders/{id}`) com a situação
 * e o pagamento pedidos (sempre com um PAN de teste em `card.first_digits`, que nunca pode chegar a lugar nenhum), e as
 * leituras da cadência, das transações de cartão, das divergências e das publicações. O banco é compartilhado:
 * [parkOthers] tira da vez do job as operações de outros testes.
 */
class TerminalCheckTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
    private val clock: MutableClock,
) {
    private val terminals = TerminalOperationTestSupport(payments, jdbc)

    /** Uma intenção enviada: o id, a referência (a `external_reference` da order) e o id da order. */
    data class Sent(
        val intentId: PaymentIntentId,
        val reference: String,
        val orderId: String,
    )

    fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Iniciada e ainda não enviada. */
    fun started(
        expiresIn: Duration? = null,
        amount: String = TerminalOperationTestSupport.AMOUNT,
    ): CardIntentView = terminals.start(amount = amount, expiresIn = expiresIn)

    /** Iniciada e enviada: o pedido `SENT` com um id de order novo. */
    fun sent(
        expiresIn: Duration? = null,
        amount: String = TerminalOperationTestSupport.AMOUNT,
    ): Sent {
        val started = started(expiresIn, amount)
        val reference = terminals.reference(started.intentId)
        val orderId = newOrderId()
        TerminalOperationTestSupport.stubCreate(
            reference,
            TerminalOperationTestSupport.order(reference, id = orderId, amount = amount),
        )
        payments.sendTerminalOperation(started.intentId).requestStatus shouldBe TerminalOperationRequestStatus.SENT
        return Sent(started.intentId, reference, orderId)
    }

    fun reference(intentId: PaymentIntentId): String = terminals.reference(intentId)

    fun requestId(intentId: PaymentIntentId): UUID = terminals.requestId(intentId)

    /** Quantos `POST /v1/orders` o servidor serviu com a [reference]. */
    fun creations(reference: String): Int = terminals.creations(reference)

    /** A consulta da order [orderId] responde [body]. */
    fun stubOrder(
        orderId: String,
        body: String,
    ) {
        FakePspTestServer.server.stubFor(
            get(urlEqualTo("$ORDERS/$orderId")).willReturn(
                aResponse().withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    /** Quantas consultas da order [orderId] o servidor serviu. */
    fun queries(orderId: String): Int =
        FakePspTestServer.server.findAll(getRequestedFor(urlEqualTo("$ORDERS/$orderId"))).size

    /** Quantas buscas pela [reference] o servidor serviu. */
    fun searches(reference: String): Int =
        FakePspTestServer.server
            .findAll(getRequestedFor(urlEqualTo("$ORDERS?external_reference=$reference")))
            .size

    /** Tira da vez do job todas as operações de terminal do banco, menos a [mine], sem aviso pendente. */
    fun parkOthers(mine: PaymentIntentId) {
        jdbc
            .sql(
                "UPDATE payments.terminal_operation SET next_check_at = :far, requested_at = NULL " +
                    "WHERE intent_id <> :mine",
            ).param("far", Timestamp.from(now() + Duration.ofDays(FAR_DAYS)))
            .param("mine", mine.value)
            .update()
    }

    /** Põe a verificação da intenção [id] devida agora. */
    fun dueNow(id: PaymentIntentId) {
        jdbc
            .sql("UPDATE payments.terminal_operation SET next_check_at = :at WHERE intent_id = :id")
            .param("at", Timestamp.from(now()))
            .param("id", id.value)
            .update() shouldBe 1
    }

    /** A cadência e o que a verificação gravou da intenção [id]. */
    data class Row(
        val nextCheckAt: Instant,
        val checks: Int,
        val requestedAt: Instant?,
        val lastState: String?,
        val lastFinal: Boolean?,
        val heldReason: String?,
    )

    fun row(id: PaymentIntentId): Row =
        jdbc
            .sql(
                "SELECT next_check_at, checks, requested_at, last_state, last_final, held_reason " +
                    "FROM payments.terminal_operation WHERE intent_id = :id",
            ).param("id", id.value)
            .query { rs, _ ->
                Row(
                    rs.getTimestamp("next_check_at").toInstant(),
                    rs.getInt("checks"),
                    rs.getTimestamp("requested_at")?.toInstant(),
                    rs.getString("last_state"),
                    rs.getObject("last_final") as Boolean?,
                    rs.getString("held_reason"),
                )
            }.single()

    fun intent(id: PaymentIntentId): PaymentIntentSummary = checkNotNull(payments.intent(id))

    fun failureCode(id: PaymentIntentId): String? =
        jdbc
            .sql("SELECT failure_reason FROM payments.payment_intent WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> java.util.Optional.ofNullable(rs.getString(1)) }
            .single()
            .orElse(null)

    fun cardTransactions(id: PaymentIntentId): List<CardTransactionView> = payments.cardTransactions(id)

    /** Os `PaymentSucceeded` da intenção [id] guardados no outbox. */
    fun publications(id: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", PaymentSucceeded::class.java.name)
            .param("intent", "%${id.value}%")
            .query(Int::class.java)
            .single()

    fun discrepancyKinds(id: PaymentIntentId): List<String> =
        jdbc
            .sql("SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :id ORDER BY observed_at")
            .param("id", id.value)
            .query { rs, _ -> rs.getString(1) }
            .list()

    /** Quantas linhas, em [table], trazem o PAN de teste da resposta em alguma coluna de texto. */
    fun rowsWithTestPan(table: String): Int =
        jdbc
            .sql("SELECT count(*) FROM $table t WHERE CAST(t AS text) LIKE :pan")
            .param("pan", "%$TEST_PAN%")
            .query(Int::class.java)
            .single()

    companion object {
        /** Um número de cartão de teste (passa no Luhn): a resposta o traz em `card.first_digits`. */
        const val TEST_PAN = "4111111111111111"
        const val APPROVED_AT = "2026-11-27T10:05:00.123Z"
        private const val FAR_DAYS = 3650L
        private const val ID_LENGTH = 20
        private val ID_CHARS = ('A'..'Z') + ('0'..'9')

        fun newOrderId(): String = "ORD" + (1..ID_LENGTH).map { ID_CHARS.random() }.joinToString("")

        fun newPaymentId(): String = "PAY" + (1..ID_LENGTH).map { ID_CHARS.random() }.joinToString("")

        /** Um pagamento da order no protocolo do `FAKE_PSP`, com o PAN de teste em `first_digits`. */
        fun payment(
            id: String = newPaymentId(),
            status: String = "processed",
            amount: String = TerminalOperationTestSupport.AMOUNT,
            approvedAt: String = APPROVED_AT,
        ): String =
            """{"id":"$id","amount":"$amount","paid_amount":"$amount","status":"$status",""" +
                """"authorization_code":"a1b2c3","payment_method":{"id":"master","type":"credit_card"},""" +
                """"card":{"first_digits":"$TEST_PAN","last_digits":"4321"},"date_approved":"$approvedAt"}"""

        /** A order [orderId] da [reference], com a [status] e os [payments] (JSON cru). */
        @Suppress("LongParameterList") // um campo da order por parâmetro, com os do pedido como padrão
        fun order(
            orderId: String,
            reference: String,
            status: String,
            vararg payments: String,
            terminal: String = TerminalOperationTestSupport.TERMINAL,
            amount: String = TerminalOperationTestSupport.AMOUNT,
        ): String =
            """{"id":"$orderId","type":"point","status":"$status","external_reference":"$reference",""" +
                """"total_amount":"$amount","config":{"point":{"terminal_id":"$terminal"}},""" +
                """"transactions":{"payments":[${payments.joinToString(",")}]}}"""
    }
}
