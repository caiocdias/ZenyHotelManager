package com.zeny.hotel.payments

import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.AMOUNT
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDER_ID
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.TERMINAL
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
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

    fun requestRows(): Int = jdbc.sql("SELECT count(*) FROM payments.provider_request").query(Int::class.java).single()

    companion object {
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
