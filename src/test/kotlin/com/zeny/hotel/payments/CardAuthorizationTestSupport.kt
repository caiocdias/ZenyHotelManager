package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID

/**
 * Apoio dos testes da pré-autorização TEF (E19 do M7): pré-autorizações novas pela [PaymentsApi], o reporte do
 * terminal (o mesmo do [CardPaymentsTestSupport]) e as contagens que os testes conferem direto no banco.
 */
class CardAuthorizationTestSupport(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
) {
    val reports = CardPaymentsTestSupport(payments, jdbc)

    /** O destino da última pré-autorização iniciada por [start], para contar o que ela não pode ter criado. */
    var lastTarget: UUID = UuidV7.generate()
        private set

    fun start(
        amount: String = AMOUNT,
        expiresIn: Duration? = null,
    ): CardAuthorizationId {
        lastTarget = UuidV7.generate()
        return payments
            .startCardAuthorization(
                CardAuthorizationRequest(
                    PaymentPurpose("test.deposit"),
                    PaymentTarget("test.target", lastTarget),
                    Money.of(amount),
                    CardMode.TEF,
                    expiresIn,
                ),
            ).id
    }

    fun statusOf(id: CardAuthorizationId): String =
        jdbc
            .sql("SELECT status FROM payments.card_authorization WHERE id = :id")
            .param("id", id.value)
            .query(String::class.java)
            .single()

    fun reportRows(id: CardAuthorizationId): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.card_authorization_report WHERE authorization_id = :id")
            .param("id", id.value)
            .query(Int::class.java)
            .single()

    fun outcomes(id: CardAuthorizationId): List<String> =
        jdbc
            .sql(
                "SELECT outcome FROM payments.card_authorization_report WHERE authorization_id = :id " +
                    "ORDER BY reported_at, id",
            ).param("id", id.value)
            .query(String::class.java)
            .list()
            .filterNotNull()

    fun authorizationRows(): Int =
        jdbc.sql("SELECT count(*) FROM payments.card_authorization").query(Int::class.java).single()

    /** As intenções de pagamento e os [PaymentSucceeded] do outbox para o destino da última pré-autorização. */
    fun intentsAndEvents(): Pair<Int, Int> {
        val intents =
            jdbc
                .sql("SELECT count(*) FROM payments.payment_intent WHERE target_id = :target")
                .param("target", lastTarget)
                .query(Int::class.java)
                .single()
        val events =
            jdbc
                .sql(
                    "SELECT count(*) FROM shared.event_publication " +
                        "WHERE event_type = :type AND serialized_event LIKE :target",
                ).param("type", PaymentSucceeded::class.java.name)
                .param("target", "%$lastTarget%")
                .query(Int::class.java)
                .single()
        return intents to events
    }

    /** A trilha das ações de pré-autorização como texto, com os retratos antes e depois. */
    fun trail(): List<String> =
        jdbc
            .sql(
                "SELECT concat(action, ' ', entity_type, ' ', CAST(before_state AS text), ' ', " +
                    "CAST(after_state AS text)) FROM audit.audit_entry " +
                    "WHERE action LIKE 'payments.card-authorization%' ORDER BY occurred_at, id",
            ).query(String::class.java)
            .list()
            .filterNotNull()
}
