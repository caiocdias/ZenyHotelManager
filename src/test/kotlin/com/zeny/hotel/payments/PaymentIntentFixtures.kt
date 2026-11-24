package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Intenções de um provedor integrado de teste (`PIX_TEST`, sem bean de provedor), gravadas direto pela
 * [PaymentIntentStore] numa transação própria, em cada situação do ciclo de vida. O destino é de teste
 * (`test.target`), que o listener do `billing` ignora.
 */
class PaymentIntentFixtures(
    private val store: PaymentIntentStore,
    private val transactions: TransactionTemplate,
    private val jdbc: JdbcClient,
) {
    fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    /** Pendente no provedor, com uma referência gerada pelo servidor e a validade de uma hora. */
    fun pending(amount: String): PaymentIntent = save(amount) { it }

    fun succeeded(
        amount: String,
        endToEndId: String = endToEndId(),
    ): PaymentIntent = save(amount) { it.apply { markSucceeded(it.providerReference, now(), endToEndId) } }

    fun failed(amount: String): PaymentIntent = save(amount) { it.apply { markFailed("PROVIDER_REJECTED", now()) } }

    fun expired(amount: String): PaymentIntent =
        save(amount, createdAt = now() - Duration.ofHours(2), expiresAt = now() - Duration.ofHours(1)) {
            it.apply { expire(now()) }
        }

    /** O `endToEndId` gravado na intenção. */
    fun endToEndIdOf(intent: PaymentIntent): String? =
        jdbc
            .sql("SELECT end_to_end_id FROM payments.payment_intent WHERE id = :id")
            .param("id", intent.id.value)
            .query(String::class.java)
            .optional()
            .orElse(null)

    /** As entradas da trilha da [action], em ordem de gravação, de todas as entidades ou só da [entityId]. */
    fun trail(
        action: String,
        entityId: Any? = null,
    ): List<TrailEntry> =
        jdbc
            .sql(
                "SELECT entity_type, entity_id, user_id, CAST(before_state AS text) AS b, " +
                    "CAST(after_state AS text) AS a FROM audit.audit_entry WHERE action = :action " +
                    "AND (CAST(:entity AS text) IS NULL OR entity_id = CAST(:entity AS text)) " +
                    "ORDER BY occurred_at, id",
            ).param("action", action)
            .param("entity", entityId?.toString())
            .query { rs, _ ->
                TrailEntry(
                    rs.getString("entity_type"),
                    rs.getString("entity_id"),
                    rs.getObject("user_id", UUID::class.java),
                    rs.getString("b"),
                    rs.getString("a"),
                )
            }.list()

    /** Uma entrada da trilha: a entidade, o usuário (nulo = o sistema) e os retratos em JSON. */
    data class TrailEntry(
        val entityType: String?,
        val entityId: String?,
        val userId: UUID?,
        val before: String?,
        val after: String?,
    )

    private fun save(
        amount: String,
        createdAt: Instant = now(),
        expiresAt: Instant = createdAt + Duration.ofHours(1),
        settle: (PaymentIntent) -> PaymentIntent,
    ): PaymentIntent =
        checkNotNull(
            transactions.execute {
                val intent =
                    PaymentIntent.start(
                        PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of(amount),
                        PIX_TEST,
                        null,
                        createdAt,
                        expiresAt,
                    )
                intent.markPending(PaymentIdentifiers.newServerReference())
                settle(intent).also { settled ->
                    store.add(settled)
                    store.flush()
                }
            },
        )

    companion object {
        val PURPOSE = PaymentPurpose("test.payment")
        val PIX_TEST = PaymentProviderCode("PIX_TEST")
        private const val SUFFIX = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private const val SUFFIX_LENGTH = 11

        /** Um `endToEndId` novo no padrão do BCB. */
        fun endToEndId(): String = "E12345678202611211500" + (1..SUFFIX_LENGTH).map { SUFFIX.random() }.joinToString("")
    }
}
