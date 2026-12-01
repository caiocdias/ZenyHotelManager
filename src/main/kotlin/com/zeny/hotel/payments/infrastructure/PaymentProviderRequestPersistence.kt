package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.ProviderRequestCounts
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.UuidV7
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

interface PaymentProviderRequestJpaRepository : JpaRepository<PaymentProviderRequest, UUID> {
    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.providerValue = :provider AND r.operation = :operation " +
            "AND r.idempotencyReference = :reference",
    )
    fun findByKey(
        provider: String,
        operation: ProviderRequestOperation,
        reference: String,
    ): PaymentProviderRequest?

    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.paymentIntentIdValue = :intent AND r.operation = :operation",
    )
    fun findByIntent(
        intent: UUID,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest?

    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.cardAuthorizationIdValue = :authorization " +
            "AND r.operation = :operation",
    )
    fun findByAuthorization(
        authorization: UUID,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest?

    // Só os pedidos de intenção: os da pré-autorização não aparecem na API de pedidos (D5 da E23 do M7).
    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.paymentIntentIdValue IS NOT NULL AND r.id > :after " +
            "ORDER BY r.id",
    )
    fun after(
        after: UUID,
        pageable: Pageable,
    ): List<PaymentProviderRequest>

    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.paymentIntentIdValue IS NOT NULL AND r.status = :status " +
            "AND r.id > :after ORDER BY r.id",
    )
    fun afterWithStatus(
        status: ProviderRequestStatus,
        after: UUID,
        pageable: Pageable,
    ): List<PaymentProviderRequest>

    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.cardAuthorizationIdValue IS NOT NULL AND r.id > :after " +
            "ORDER BY r.id",
    )
    fun afterAuthorization(
        after: UUID,
        pageable: Pageable,
    ): List<PaymentProviderRequest>

    @Query(
        "SELECT r FROM PaymentProviderRequest r WHERE r.cardAuthorizationIdValue IS NOT NULL " +
            "AND r.status = :status AND r.id > :after ORDER BY r.id",
    )
    fun afterAuthorizationWithStatus(
        status: ProviderRequestStatus,
        after: UUID,
        pageable: Pageable,
    ): List<PaymentProviderRequest>
}

/**
 * Os pedidos ao provedor por JPA (a entidade) e JDBC (a gravação idempotente, a tomada e a fila). Cada compare-and-set
 * da tomada roda numa transação própria (`REQUIRES_NEW`): a tomada precisa valer antes da chamada ao provedor, que
 * acontece fora de transação, e sobreviver a quem a desfaz. Todo compare-and-set sobe a `version`, então uma entidade
 * lida antes da tomada não grava por cima dela.
 */
@Component
@Suppress("TooManyFunctions") // um método por consulta ou compare-and-set do pedido
class JpaPaymentProviderRequestStore(
    private val requests: PaymentProviderRequestJpaRepository,
    private val entityManager: EntityManager,
    private val jdbc: JdbcClient,
    transactionManager: PlatformTransactionManager,
) : PaymentProviderRequestStore {
    private val ownTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    // Descarrega antes a intenção ou a devolução criada na mesma transação, que a FK do pedido exige. Sem alvo no
    // ON CONFLICT: qualquer das chaves únicas (por recurso ou pela referência) cai no pedido que já existe.
    override fun recordIfAbsent(request: PaymentProviderRequest): PaymentProviderRequest {
        requests.flush()
        jdbc
            .sql(
                """
                INSERT INTO payments.provider_request
                    (id, operation, provider, payment_intent_id, card_authorization_id, refund_id,
                     idempotency_reference, status, attempts, next_attempt_at, in_flight, created_at, updated_at, version)
                VALUES (:id, :operation, :provider, :intent, :authorization, :refund, :reference, :status, 0,
                        :nextAttemptAt, false, :createdAt, :updatedAt, 0)
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", request.id)
            .param("operation", request.operation.name)
            .param("provider", request.provider.value)
            .param("intent", request.paymentIntentId?.value)
            .param("authorization", request.cardAuthorizationId?.value)
            .param("refund", request.refundId)
            .param("reference", request.idempotencyReference)
            .param("status", request.status.name)
            .param("nextAttemptAt", request.nextAttemptAt.atOffset(ZoneOffset.UTC))
            .param("createdAt", request.createdAt.atOffset(ZoneOffset.UTC))
            .param("updatedAt", request.updatedAt.atOffset(ZoneOffset.UTC))
            .update()
        return checkNotNull(
            requests.findByKey(request.provider.value, request.operation, request.idempotencyReference),
        ) { "Pedido ao provedor ${request.id} não gravado nem encontrado pela chave" }
    }

    @Transactional(readOnly = true)
    override fun find(id: UUID): PaymentProviderRequest? = requests.findById(id).orElse(null)

    @Transactional(readOnly = true)
    override fun findByIntent(
        intentId: PaymentIntentId,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest? = requests.findByIntent(intentId.value, operation)

    @Transactional(readOnly = true)
    override fun findByAuthorization(
        authorizationId: CardAuthorizationId,
        operation: ProviderRequestOperation,
    ): PaymentProviderRequest? = requests.findByAuthorization(authorizationId.value, operation)

    override fun page(
        status: ProviderRequestStatus?,
        after: UUID?,
        limit: Int,
    ): List<PaymentProviderRequest> {
        val pageable = PageRequest.of(0, limit)
        // Sem cursor, depois do menor UUID: todos.
        val cursor = after ?: UUID(0, 0)
        val byStatus = status ?: return requests.after(cursor, pageable)
        return requests.afterWithStatus(byStatus, cursor, pageable)
    }

    override fun pageByAuthorization(
        status: ProviderRequestStatus?,
        after: UUID?,
        limit: Int,
    ): List<PaymentProviderRequest> {
        val pageable = PageRequest.of(0, limit)
        val cursor = after ?: UUID(0, 0)
        val byStatus = status ?: return requests.afterAuthorization(cursor, pageable)
        return requests.afterAuthorizationWithStatus(byStatus, cursor, pageable)
    }

    override fun findForUpdate(id: UUID): PaymentProviderRequest? =
        entityManager.find(PaymentProviderRequest::class.java, id)?.also {
            // Relê com a linha travada: já carregada nesta transação, a entidade traria o estado lido antes da trava.
            entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE)
        }

    @Transactional
    override fun save(request: PaymentProviderRequest) {
        requests.saveAndFlush(request)
    }

    override fun tryClaimWrite(
        id: UUID,
        now: Instant,
        until: Instant,
        environment: PaymentProviderEnvironment,
    ): UUID? =
        claim(
            """
            UPDATE payments.provider_request
               SET in_flight = true, claim_token = :token, claimed_until = :until, claimed_environment = :environment,
                   version = version + 1
             WHERE id = :id AND status = 'PENDING' AND in_flight = false AND next_attempt_at <= :now
            """.trimIndent(),
            "id" to id,
            "now" to now.atOffset(ZoneOffset.UTC),
            "until" to until.atOffset(ZoneOffset.UTC),
            "environment" to environment.name,
        )

    override fun tryClaimReconciliation(
        id: UUID,
        now: Instant,
        until: Instant,
    ): UUID? =
        claim(
            """
            UPDATE payments.provider_request
               SET claim_token = :token, claimed_until = :until, version = version + 1
             WHERE id = :id AND status = 'PENDING' AND in_flight = true
               AND (claimed_until IS NULL OR claimed_until < :now) AND next_attempt_at <= :now
            """.trimIndent(),
            "id" to id,
            "now" to now.atOffset(ZoneOffset.UTC),
            "until" to until.atOffset(ZoneOffset.UTC),
        )

    override fun renewForResend(
        id: UUID,
        token: UUID,
        until: Instant,
        environment: PaymentProviderEnvironment,
    ): UUID? =
        claim(
            """
            UPDATE payments.provider_request
               SET claim_token = :token, claimed_until = :until, claimed_environment = :environment,
                   version = version + 1
             WHERE id = :id AND claim_token = :current AND status = 'PENDING'
            """.trimIndent(),
            "id" to id,
            "current" to token,
            "until" to until.atOffset(ZoneOffset.UTC),
            "environment" to environment.name,
        )

    override fun dueIds(
        now: Instant,
        limit: Int,
        providers: Collection<PaymentProviderCode>?,
    ): List<UUID> {
        if (providers?.isEmpty() == true) return emptyList()
        val byProvider = if (providers == null) "" else "AND provider IN (:providers)"
        val statement =
            jdbc
                .sql(
                    """
                    SELECT id FROM payments.provider_request
                     WHERE status = 'PENDING' AND next_attempt_at <= :now
                       AND (claimed_until IS NULL OR claimed_until < :now) $byProvider
                     ORDER BY next_attempt_at, created_at
                     LIMIT :limit
                    """.trimIndent(),
                ).param("now", now.atOffset(ZoneOffset.UTC))
                .param("limit", limit)
        return (providers?.let { codes -> statement.param("providers", codes.map { it.value }) } ?: statement)
            .query { rs, _ -> checkNotNull(rs.getObject(1, UUID::class.java)) }
            .list()
    }

    override fun countByStatus(provider: PaymentProviderCode): ProviderRequestCounts {
        val rows =
            jdbc
                .sql(
                    "SELECT status, count(*), count(*) FILTER (WHERE in_flight) FROM payments.provider_request " +
                        "WHERE provider = :provider GROUP BY status",
                ).param("provider", provider.value)
                .query { rs, _ -> ProviderRequestStatus.valueOf(rs.getString(1)) to (rs.getLong(2) to rs.getLong(3)) }
                .list()
                .toMap()

        fun count(status: ProviderRequestStatus) = rows[status]?.first ?: 0L

        fun marked(status: ProviderRequestStatus) = rows[status]?.second ?: 0L
        // Só a escrita em curso ou incerta: um DISMISSED com a marca é abandono, não escrita em curso.
        return ProviderRequestCounts(
            pending = count(ProviderRequestStatus.PENDING),
            sent = count(ProviderRequestStatus.SENT),
            failed = count(ProviderRequestStatus.FAILED),
            dismissed = count(ProviderRequestStatus.DISMISSED),
            inFlight = marked(ProviderRequestStatus.PENDING) + marked(ProviderRequestStatus.FAILED),
        )
    }

    /** Um compare-and-set da tomada em transação própria: o token novo se a linha mudou, senão `null`. */
    private fun claim(
        sql: String,
        vararg params: Pair<String, Any>,
    ): UUID? {
        val token = UuidV7.generate()
        val changed =
            ownTransaction.execute {
                params
                    .fold(
                        jdbc.sql(sql).param("token", token),
                    ) { statement, (name, value) -> statement.param(name, value) }
                    .update()
            }
        return token.takeIf { changed == 1 }
    }
}
