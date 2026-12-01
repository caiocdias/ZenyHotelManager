package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.APPROVED_AT
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.TEST_PAN
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newOrderId
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.newPaymentId
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.AMOUNT
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDER_ID
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.TERMINAL
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Apoio dos testes da pré-autorização no Smart POS (E23 do M7): pré-autorizações novas pela [PaymentsApi], a referência
 * e o pedido gravados, a order de pré-autorização no protocolo do `FAKE_PSP` e as contagens que os testes conferem
 * direto no banco. As ordens servidas e as buscas por referência são as do [TerminalOperationTestSupport].
 */
class TerminalAuthorizationTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    /** Uma pré-autorização Smart POS no terminal [alias], de [amount]. */
    fun start(
        alias: String = TerminalOperationTestSupport.ALIAS,
        amount: String = AMOUNT,
        expiresIn: Duration? = null,
    ): CardAuthorizationId =
        payments
            .startCardAuthorization(
                CardAuthorizationRequest(
                    PaymentPurpose("test.deposit"),
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(amount),
                    CardMode.SMART_POS,
                    expiresIn,
                    alias,
                ),
            ).id

    /** A referência do servidor do pedido (o `external_reference` e a chave idempotente da order). */
    fun reference(id: CardAuthorizationId): String =
        jdbc
            .sql(
                "SELECT idempotency_reference FROM payments.provider_request WHERE card_authorization_id = :id " +
                    "AND operation = 'START_TERMINAL_AUTHORIZATION'",
            ).param("id", id.value)
            .query(String::class.java)
            .single()

    /** O id do pedido `START_TERMINAL_AUTHORIZATION`. */
    fun requestId(id: CardAuthorizationId): UUID =
        jdbc
            .sql(
                "SELECT id FROM payments.provider_request WHERE card_authorization_id = :id " +
                    "AND operation = 'START_TERMINAL_AUTHORIZATION'",
            ).param("id", id.value)
            .query(UUID::class.java)
            .single()

    /** Quantos pedidos a pré-autorização tem, de qualquer operação. */
    fun requests(id: CardAuthorizationId): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.provider_request WHERE card_authorization_id = :id")
            .param("id", id.value)
            .query(Int::class.java)
            .single()

    fun statusOf(id: CardAuthorizationId): String =
        jdbc
            .sql("SELECT status FROM payments.card_authorization WHERE id = :id")
            .param("id", id.value)
            .query(String::class.java)
            .single()

    /** Quantas pré-autorizações e quantas linhas de terminal existem (para provar que nada foi gravado). */
    fun rows(): Pair<Int, Int> =
        jdbc.sql("SELECT count(*) FROM payments.card_authorization").query(Int::class.java).single() to
            jdbc.sql("SELECT count(*) FROM payments.terminal_authorization").query(Int::class.java).single()

    /** Uma pré-autorização enviada: o id, a referência (a `external_reference` da order) e o id da order. */
    data class Sent(
        val id: CardAuthorizationId,
        val reference: String,
        val orderId: String,
    )

    /** Iniciada e enviada: o pedido `SENT` com um id de order novo (a order criada ainda sem aprovação). */
    fun sent(
        expiresIn: Duration? = null,
        amount: String = AMOUNT,
    ): Sent {
        val id = start(amount = amount, expiresIn = expiresIn)
        val reference = reference(id)
        val orderId = newOrderId()
        TerminalOperationTestSupport.stubCreate(reference, order(reference, id = orderId, amount = amount))
        payments.sendCardAuthorization(id).requestStatus shouldBe TerminalOperationRequestStatus.SENT
        return Sent(id, reference, orderId)
    }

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

    /** O cancelamento da order [orderId] responde [status] e [body]. */
    fun stubCancel(
        orderId: String,
        status: Int,
        body: String = "",
    ) {
        FakePspTestServer.server.stubFor(
            post(urlEqualTo("$ORDERS/$orderId/cancel")).willReturn(
                aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body),
            ),
        )
    }

    /** Quantos `POST …/cancel` o servidor serviu para a order [orderId]. */
    fun cancels(orderId: String): Int =
        FakePspTestServer.server.findAll(postRequestedFor(urlEqualTo("$ORDERS/$orderId/cancel"))).size

    /** Quantas consultas da order [orderId] o servidor serviu. */
    fun queries(orderId: String): Int =
        FakePspTestServer.server
            .findAll(
                com.github.tomakehurst.wiremock.client.WireMock
                    .getRequestedFor(urlEqualTo("$ORDERS/$orderId")),
            ).size

    /** O pedido `CANCEL_TERMINAL_AUTHORIZATION` da pré-autorização: a situação, a referência e a última falha. */
    data class CancelRow(
        val id: UUID,
        val status: String,
        val reference: String,
        val remoteRef: String?,
        val lastFailure: String?,
    )

    fun cancelRows(id: CardAuthorizationId): List<CancelRow> =
        jdbc
            .sql(
                "SELECT id, status, idempotency_reference, remote_ref, last_failure FROM payments.provider_request " +
                    "WHERE card_authorization_id = :id AND operation = 'CANCEL_TERMINAL_AUTHORIZATION'",
            ).param("id", id.value)
            .query { rs, _ ->
                CancelRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("status"),
                    rs.getString("idempotency_reference"),
                    rs.getString("remote_ref"),
                    rs.getString("last_failure"),
                )
            }.list()

    /** A cadência e o que a verificação gravou da pré-autorização [id]. */
    data class Row(
        val nextCheckAt: Instant,
        val checks: Int,
        val requestedAt: Instant?,
        val lastState: String?,
        val lastFinal: Boolean?,
        val heldReason: String?,
    )

    fun row(id: CardAuthorizationId): Row =
        jdbc
            .sql(
                "SELECT next_check_at, checks, requested_at, last_state, last_final, held_reason " +
                    "FROM payments.terminal_authorization WHERE authorization_id = :id",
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

    /** Tira da vez do job todas as pré-autorizações do banco, menos a [mine], sem aviso pendente. */
    fun parkOthers(mine: CardAuthorizationId) {
        jdbc
            .sql(
                "UPDATE payments.terminal_authorization SET next_check_at = :far, requested_at = NULL " +
                    "WHERE authorization_id <> :mine",
            ).param("far", Timestamp.from(Instant.now() + Duration.ofDays(FAR_DAYS)))
            .param("mine", mine.value)
            .update()
    }

    /** Põe a verificação da pré-autorização [id] devida em [at]. */
    fun dueAt(
        id: CardAuthorizationId,
        at: Instant,
    ) {
        jdbc
            .sql("UPDATE payments.terminal_authorization SET next_check_at = :at WHERE authorization_id = :id")
            .param("at", Timestamp.from(at))
            .param("id", id.value)
            .update() shouldBe 1
    }

    /** O que está gravado da aprovação na `card_authorization`. */
    data class Approval(
        val status: String,
        val validUntil: Instant?,
        val terminalId: String?,
        val nsu: String?,
        val authorizationCode: String?,
        val brand: String?,
        val last4: String?,
        val providerPaymentId: String?,
    )

    fun approval(id: CardAuthorizationId): Approval =
        jdbc
            .sql(
                "SELECT status, valid_until, terminal_id, nsu, authorization_code, brand, last4, provider_payment_id " +
                    "FROM payments.card_authorization WHERE id = :id",
            ).param("id", id.value)
            .query { rs, _ ->
                Approval(
                    rs.getString("status"),
                    rs.getTimestamp("valid_until")?.toInstant(),
                    rs.getString("terminal_id"),
                    rs.getString("nsu"),
                    rs.getString("authorization_code"),
                    rs.getString("brand"),
                    rs.getString("last4"),
                    rs.getString("provider_payment_id"),
                )
            }.single()

    /** Quantas divergências `PROVIDER` a pré-autorização tem. */
    fun providerReports(id: CardAuthorizationId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM payments.card_authorization_report " +
                    "WHERE authorization_id = :id AND source = 'PROVIDER' AND outcome = 'DISCREPANCY' " +
                    "AND kind = 'PRE_AUTHORIZATION'",
            ).param("id", id.value)
            .query(Int::class.java)
            .single()

    /** Quantas linhas, em [table], trazem o PAN de teste da resposta em alguma coluna de texto. */
    fun rowsWithTestPan(table: String): Int =
        jdbc
            .sql("SELECT count(*) FROM $table t WHERE CAST(t AS text) LIKE :pan")
            .param("pan", "%$TEST_PAN%")
            .query(Int::class.java)
            .single()

    /** O texto dos retratos da trilha das entidades da pré-autorização [id] (ela e os reportes dela). */
    fun trailText(id: CardAuthorizationId): String =
        jdbc
            .sql(
                "SELECT coalesce(string_agg(concat(a.action, ' ', a.before_state, ' ', a.after_state), ' '), '') " +
                    "FROM audit.audit_entry a WHERE a.entity_id = CAST(:id AS text) " +
                    "OR a.entity_id IN (SELECT CAST(r.id AS text) FROM payments.card_authorization_report r " +
                    "WHERE r.authorization_id = :id)",
            ).param("id", id.value)
            .query(String::class.java)
            .single()

    fun requestRows(): Int = jdbc.sql("SELECT count(*) FROM payments.provider_request").query(Int::class.java).single()

    companion object {
        private const val FAR_DAYS = 3650L

        /** O pagamento `action_required`/`waiting_capture` da order autorizada, com o PAN de teste na resposta. */
        fun authorizedPayment(
            id: String = newPaymentId(),
            amount: String = AMOUNT,
            approvedAt: String = APPROVED_AT,
        ): String =
            """{"id":"$id","amount":"$amount","status":"action_required","status_detail":"waiting_capture",""" +
                """"authorization_code":"a1b2c3","payment_method":{"id":"master","type":"credit_card"},""" +
                """"card":{"first_digits":"$TEST_PAN","last_digits":"4321"},"date_approved":"$approvedAt"}"""

        /** A order autorizada do `FAKE_PSP`: `action_required`/`waiting_capture`, captura manual e o pagamento. */
        @Suppress("LongParameterList") // uma coluna da order por parâmetro, com os valores válidos como padrão
        fun authorizedOrder(
            reference: String,
            id: String = ORDER_ID,
            terminal: String = TERMINAL,
            amount: String = AMOUNT,
            payment: String = authorizedPayment(amount = amount),
        ): String =
            """{"id":"$id","type":"point","status":"action_required","status_detail":"waiting_capture",""" +
                """"capture_mode":"manual","external_reference":"$reference","total_amount":"$amount",""" +
                """"config":{"point":{"terminal_id":"$terminal"}},"transactions":{"payments":[$payment]}}"""

        /**
         * A order de pré-autorização no protocolo do `FAKE_PSP`: `capture_mode: manual` (ou, com [capture] nulo, sem o
         * campo, a de venda), `created` por padrão.
         */
        @Suppress("LongParameterList") // uma coluna da order por parâmetro, com os valores válidos como padrão
        fun order(
            reference: String,
            status: String = "created",
            id: String = ORDER_ID,
            terminal: String = TERMINAL,
            amount: String = AMOUNT,
            capture: String? = "manual",
        ): String {
            val mode = capture?.let { ""","capture_mode":"$it"""" }.orEmpty()
            return """{"id":"$id","type":"point","status":"$status","external_reference":"$reference",""" +
                """"total_amount":"$amount","config":{"point":{"terminal_id":"$terminal"}}$mode,""" +
                """"transactions":{"payments":[]}}"""
        }
    }
}
