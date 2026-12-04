package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.IntentTerminalOrder
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefund
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.Money
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

interface PaymentIntentJpaRepository : JpaRepository<PaymentIntent, UUID> {
    /** A chave de confirmação: única fora do `MANUAL` (índice parcial `payment_intent_provider_reference_uk`). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM PaymentIntent i WHERE i.providerValue = :provider AND i.providerReference = :reference")
    fun findForConfirmation(
        provider: String,
        reference: String,
    ): PaymentIntent?
}

/** As intenções por JPA, na transação corrente. */
@Component
class JpaPaymentIntentStore(
    private val intents: PaymentIntentJpaRepository,
    private val entityManager: EntityManager,
    private val jdbc: JdbcClient,
) : PaymentIntentStore {
    override fun intent(id: PaymentIntentId): PaymentIntent? = intents.findById(id.value).orElse(null)

    override fun intentForUpdate(id: PaymentIntentId): PaymentIntent? =
        entityManager.find(PaymentIntent::class.java, id.value)?.also {
            // Relê com a linha travada: já carregada nesta transação, a entidade traria o estado lido antes da trava.
            entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE)
        }

    override fun intentForConfirmation(
        provider: PaymentProviderCode,
        providerReference: String,
    ): PaymentIntent? {
        require(provider != PaymentProviderCode.MANUAL) { "O MANUAL repete referência e não tem confirmação posterior" }
        return intents.findForConfirmation(provider.value, providerReference)
    }

    override fun endToEndIdUsedByAnother(
        endToEndId: String,
        except: PaymentIntentId,
    ): Boolean =
        jdbc
            .sql(
                "SELECT EXISTS (SELECT 1 FROM payments.payment_intent WHERE end_to_end_id = :endToEndId " +
                    "AND id <> :except)",
            ).param("endToEndId", endToEndId)
            .param("except", except.value)
            .query(Boolean::class.java)
            .single()

    override fun overdueTefIntents(
        now: Instant,
        limit: Int,
    ): List<PaymentIntentId> =
        jdbc
            .sql(
                "SELECT id FROM payments.payment_intent WHERE provider = 'TEF' AND status = 'PENDING' " +
                    "AND expires_at <= :now ORDER BY expires_at, id LIMIT :limit",
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("limit", limit)
            .query { rs, _ -> PaymentIntentId(rs.getObject(1, UUID::class.java)) }
            .list()

    override fun latestCaptureOf(authorizationId: CardAuthorizationId): PaymentIntent? =
        jdbc
            .sql(
                "SELECT id FROM payments.payment_intent WHERE card_authorization_id = :authorization " +
                    "ORDER BY created_at DESC, id DESC LIMIT 1",
            ).param("authorization", authorizationId.value)
            .query { rs, _ -> checkNotNull(rs.getObject(1, UUID::class.java)) }
            .optional()
            .map { intents.findById(it).orElse(null) }
            .orElse(null)

    override fun refundedAmounts(ids: Collection<PaymentIntentId>): Map<PaymentIntentId, Money> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                "SELECT intent_id, sum(amount) FROM payments.refund " +
                    "WHERE intent_id IN (:intents) AND status = 'SUCCEEDED' GROUP BY intent_id",
            ).param("intents", ids.map { it.value })
            .query { rs, _ ->
                PaymentIntentId(checkNotNull(rs.getObject(1, UUID::class.java))) to Money.of(rs.getBigDecimal(2))
            }.list()
            .toMap()
    }

    override fun intents(ids: Collection<PaymentIntentId>): List<PaymentIntent> =
        if (ids.isEmpty()) emptyList() else intents.findAllById(ids.map { it.value })

    override fun terminalOrder(id: PaymentIntentId): IntentTerminalOrder? =
        jdbc
            .sql(
                """
                SELECT o.held_reason IS NOT NULL AND NOT EXISTS (
                           SELECT 1 FROM payments.held_intent_resolution h WHERE h.intent_id = o.intent_id
                              AND (h.action = 'CONFIRMED' OR h.reconciliation_item_id IS NULL))
                       AND NOT EXISTS (
                           SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = o.intent_id) AS held,
                       EXISTS (SELECT 1 FROM payments.held_intent_settlement s WHERE s.intent_id = o.intent_id
                                  AND s.outcome = 'RETURNED_OUTSIDE') AS returned_outside,
                       CASE WHEN r.status = 'SENT' THEN r.remote_ref END AS order_id
                  FROM payments.terminal_operation o
                  LEFT JOIN payments.provider_request r
                    ON r.payment_intent_id = o.intent_id AND r.operation = 'START_TERMINAL_OPERATION'
                 WHERE o.intent_id = :intent
                """.trimIndent(),
            ).param("intent", id.value)
            .query { rs, _ ->
                IntentTerminalOrder(rs.getString("order_id"), rs.getBoolean("held"), rs.getBoolean("returned_outside"))
            }.optional()
            .orElse(null)

    override fun add(intent: PaymentIntent) {
        intents.save(intent)
    }

    override fun flush() = intents.flush()
}

interface PaymentRefundJpaRepository : JpaRepository<PaymentRefund, UUID>

/** As devoluções por JPA, na transação corrente. */
@Component
class JpaPaymentRefundStore(
    private val refunds: PaymentRefundJpaRepository,
    private val entityManager: EntityManager,
    private val jdbc: JdbcClient,
) : PaymentRefundStore {
    override fun add(refund: PaymentRefund) {
        refunds.save(refund)
    }

    override fun refund(id: UUID): PaymentRefund? = refunds.findById(id).orElse(null)

    override fun refunds(ids: Collection<UUID>): List<PaymentRefund> =
        if (ids.isEmpty()) emptyList() else refunds.findAllById(ids)

    override fun refundForUpdate(id: UUID): PaymentRefund? =
        entityManager.find(PaymentRefund::class.java, id)?.also {
            entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE)
        }

    override fun committedAmount(intentId: PaymentIntentId): Money {
        refunds.flush()
        return Money.of(
            jdbc
                .sql(
                    "SELECT COALESCE(sum(amount), 0) FROM payments.refund " +
                        "WHERE intent_id = :intent AND status IN ('REQUESTED', 'SUCCEEDED')",
                ).param("intent", intentId.value)
                .query(BigDecimal::class.java)
                .single(),
        )
    }

    override fun flush() = refunds.flush()
}

/** As divergências de confirmação por SQL (*append-only*: só `INSERT`). */
@Component
class JdbcConfirmationDiscrepancyStore(
    private val jdbc: JdbcClient,
) : ConfirmationDiscrepancyStore {
    override fun add(discrepancy: ConfirmationDiscrepancy) {
        jdbc
            .sql(
                "INSERT INTO payments.confirmation_discrepancy " +
                    "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at, refund_id, " +
                    "card_transaction_id) " +
                    "VALUES (:id, :intent, :kind, :amount, :endToEndId, :observedAt, :refund, :card)",
            ).param("id", discrepancy.id)
            .param("intent", discrepancy.intentId.value)
            .param("kind", discrepancy.kind.name)
            .param("amount", discrepancy.observedAmount.amount)
            .param("endToEndId", discrepancy.observedEndToEndId, Types.VARCHAR)
            .param("observedAt", discrepancy.observedAt.atOffset(ZoneOffset.UTC))
            .param("refund", discrepancy.refundId, Types.OTHER)
            .param("card", discrepancy.cardTransactionId, Types.OTHER)
            .update()
    }

    override fun recordedForIntent(
        intentId: PaymentIntentId,
        kind: ConfirmationDiscrepancyKind,
    ): Boolean =
        jdbc
            .sql(
                "SELECT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :intent AND kind = :kind)",
            ).param("intent", intentId.value)
            .param("kind", kind.name)
            .query(Boolean::class.java)
            .single()

    override fun recordedForCardTransaction(cardTransactionId: UUID): Boolean =
        jdbc
            .sql(
                "SELECT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy " +
                    "WHERE card_transaction_id = :card)",
            ).param("card", cardTransactionId)
            .query(Boolean::class.java)
            .single()

    override fun recordedForRefund(
        refundId: UUID,
        kind: ConfirmationDiscrepancyKind,
    ): Boolean =
        jdbc
            .sql(
                "SELECT EXISTS (SELECT 1 FROM payments.confirmation_discrepancy " +
                    "WHERE refund_id = :refund AND kind = :kind)",
            ).param("refund", refundId)
            .param("kind", kind.name)
            .query(Boolean::class.java)
            .single()

    override fun observedEndToEndIds(
        intentId: PaymentIntentId,
        kind: ConfirmationDiscrepancyKind,
    ): List<String> =
        jdbc
            .sql(
                "SELECT observed_end_to_end_id FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :intent AND kind = :kind",
            ).param("intent", intentId.value)
            .param("kind", kind.name)
            .query { rs, _ -> rs.getString(1) }
            .list()
            // O cartão não tem endToEndId (nulo só nele); a conferência do Pix nunca o vê.
            .filterNotNull()
}

/**
 * As tabelas *append-only* do módulo, que a partida confere ([AppendOnlyTables]): as divergências de confirmação, o
 * registro das chamadas aos provedores, o copia-e-cola das cobranças Pix, as transações de cartão, o prazo do estorno
 * TEF e os reportes dele, e a conciliação (execução, itens e resoluções).
 */
@Configuration(proxyBeanMethods = false)
class PaymentsAppendOnlyTablesConfiguration {
    @Bean
    fun paymentsAppendOnlyTables(): AppendOnlyTables =
        AppendOnlyTables {
            setOf(
                "payments.confirmation_discrepancy",
                "payments.integration_call",
                "payments.pix_charge",
                "payments.card_transaction",
                "payments.card_authorization_report",
                "payments.tef_refund",
                "payments.tef_refund_report",
                "payments.reconciliation_run",
                "payments.reconciliation_item",
                "payments.reconciliation_resolution",
                "payments.held_intent_resolution",
                "payments.held_card_authorization_resolution",
                "payments.held_intent_settlement",
                "payments.recorded_discrepancy_resolution",
            )
        }
}
