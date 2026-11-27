package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/**
 * Apoio dos testes do cartão TEF (E03 do M7): intenções novas pela [PaymentsApi], o reporte de um terminal e as
 * contagens (transações, eventos do outbox) que os testes conferem direto no banco.
 */
class CardPaymentsTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    /** Uma intenção de cartão TEF pendente, de [amount], com a validade padrão. */
    fun intent(
        amount: String = AMOUNT,
        expiresIn: Duration? = null,
    ): PaymentIntentId =
        payments
            .startCardIntent(
                CardIntentRequest(
                    PaymentPurpose("test.payment"),
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(amount),
                    CardMode.TEF,
                    expiresIn,
                ),
            ).intentId

    @Suppress("LongParameterList") // um campo de cada vez muda, o resto é válido
    fun approved(
        nsu: String = newNsu(),
        terminal: String = TERMINAL,
        amount: String = AMOUNT,
        authorization: String? = "AUTH01",
        brand: String? = "VISA",
        last4: String? = "1234",
        acquirer: String? = "STONE",
    ): CardReport =
        CardReport(
            terminalId = terminal,
            acquirer = acquirer,
            nsu = nsu,
            authorizationCode = authorization,
            brand = brand,
            last4 = last4,
            amount = Money.of(amount),
            approved = true,
        )

    fun declined(
        nsu: String? = null,
        terminal: String = TERMINAL,
        amount: String = AMOUNT,
        code: String? = "51",
    ): CardReport =
        CardReport(
            terminalId = terminal,
            nsu = nsu,
            amount = Money.of(amount),
            approved = false,
            declineCode = code,
        )

    fun transactionCount(intent: PaymentIntentId): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.card_transaction WHERE intent_id = :intent")
            .param("intent", intent.value)
            .query(Int::class.java)
            .single()

    /** Quantos eventos do [type] (a classe do evento) o outbox tem para a intenção. */
    fun publications(
        type: Class<*>,
        intent: PaymentIntentId,
    ): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", type.name)
            .param("intent", "%${intent.value}%")
            .query(Int::class.java)
            .single()

    fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    companion object {
        const val AMOUNT = "150.00"
        const val TERMINAL = "T-01"
        private const val NSU_LENGTH = 14
    }
}
