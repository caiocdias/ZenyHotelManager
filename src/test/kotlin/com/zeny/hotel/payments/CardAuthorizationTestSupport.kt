package com.zeny.hotel.payments

import com.zeny.hotel.payments.CardPaymentsTestSupport.Companion.AMOUNT
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.MutableClock
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.util.UUID

/**
 * Roda [block] com o relógio [by] à frente e o devolve no fim: o contexto e o banco são compartilhados, então nada fica
 * à frente da hora real (como o `FilesApiTest` e o `ReservationSearchApiTest`).
 */
fun MutableClock.ahead(
    by: Duration,
    block: () -> Unit,
) {
    val start = instant()
    advance(by)
    try {
        block()
    } finally {
        advance(Duration.between(instant(), start))
    }
}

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

    /** Uma pré-autorização de [amount] já aprovada pelo terminal (`AUTHORIZED`). */
    fun authorized(amount: String = AMOUNT): CardAuthorizationId {
        val id = start(amount)
        check(
            payments.reportCardAuthorizationResult(id, reports.approved(amount = amount)) == CardReportOutcome.RECORDED,
        )
        return id
    }

    /** A intenção de captura de [amount] da pré-autorização [id]. */
    fun capture(
        id: CardAuthorizationId,
        amount: String,
    ): PaymentIntentId = payments.startCardCapture(id, Money.of(amount), CAPTURE_PURPOSE).intentId

    /** O capturado e o liberado gravados na pré-autorização, como texto (`300.00`). */
    fun capturedAndReleased(id: CardAuthorizationId): Pair<String, String> =
        jdbc
            .sql("SELECT captured_amount, released_amount FROM payments.card_authorization WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> rs.getBigDecimal(1).toPlainString() to rs.getBigDecimal(2).toPlainString() }
            .single()

    /** Os resultados dos reportes de liberação da pré-autorização, em ordem. */
    fun releaseOutcomes(id: CardAuthorizationId): List<String> =
        jdbc
            .sql(
                "SELECT outcome FROM payments.card_authorization_report WHERE authorization_id = :id " +
                    "AND kind = 'RELEASE' ORDER BY reported_at, id",
            ).param("id", id.value)
            .query(String::class.java)
            .list()
            .filterNotNull()

    /** As intenções de captura da pré-autorização (`payment_intent.card_authorization_id`). */
    fun captureIntents(id: CardAuthorizationId): Int =
        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE card_authorization_id = :id")
            .param("id", id.value)
            .query(Int::class.java)
            .single()

    /** Os tipos das transações de cartão da intenção, em ordem. */
    fun transactionKinds(intent: PaymentIntentId): List<String> =
        jdbc
            .sql("SELECT kind FROM payments.card_transaction WHERE intent_id = :intent ORDER BY reported_at, id")
            .param("intent", intent.value)
            .query(String::class.java)
            .list()
            .filterNotNull()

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

    companion object {
        val CAPTURE_PURPOSE = PaymentPurpose("test.capture")
    }
}
