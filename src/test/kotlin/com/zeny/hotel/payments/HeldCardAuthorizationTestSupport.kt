package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.DivergenceKey
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationItemDraft
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationRunDraft
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.ReconciliationWindow
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Apoio dos testes da resolução da pré-autorização Smart POS segura (E30 do M7): a marca de segura na linha do
 * terminal, a execução da conciliação que cobre a vida da pré-autorização, o item da captura e as chamadas da API. Os
 * operadores, a aprovação e as chamadas HTTP são os do [HeldIntentTestSupport] (as mesmas permissões).
 */
@Suppress("LongParameterList") // o corpo, a chave e o token de cada chamada
class HeldCardAuthorizationTestSupport(
    val held: HeldIntentTestSupport,
    private val jdbc: JdbcClient,
    private val store: ReconciliationStore,
) {
    /** O que a prova precisa saber de uma pré-autorização. */
    data class Authorization(
        val id: CardAuthorizationId,
        val reference: String,
        val amount: String,
        val createdAt: Instant,
        val reportExpiresAt: Instant,
    )

    fun authorizationOf(id: CardAuthorizationId): Authorization =
        jdbc
            .sql(
                "SELECT a.amount, a.created_at, a.report_expires_at, r.idempotency_reference " +
                    "FROM payments.card_authorization a JOIN payments.provider_request r " +
                    "ON r.card_authorization_id = a.id AND r.operation = 'START_TERMINAL_AUTHORIZATION' " +
                    "WHERE a.id = :id",
            ).param("id", id.value)
            .query { rs, _ ->
                Authorization(
                    id,
                    rs.getString("idempotency_reference"),
                    rs.getBigDecimal("amount").toPlainString(),
                    rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    rs.getObject("report_expires_at", OffsetDateTime::class.java).toInstant(),
                )
            }.single()

    /** Marca a pré-autorização [id] como segura pelo [reason] (o que a verificação grava). */
    fun hold(
        id: CardAuthorizationId,
        reason: String = "UNKNOWN_STATE",
    ): Authorization {
        jdbc
            .sql("UPDATE payments.terminal_authorization SET held_reason = :reason WHERE authorization_id = :id")
            .param("reason", reason)
            .param("id", id.value)
            .update() shouldBe 1
        return authorizationOf(id)
    }

    /** O motivo gravado na linha do terminal da pré-autorização [id] (nulo: não está segura). */
    fun heldReason(id: CardAuthorizationId): String? =
        jdbc
            .sql("SELECT held_reason FROM payments.terminal_authorization WHERE authorization_id = :id")
            .param("id", id.value)
            .query(String::class.java)
            .optional()
            .orElse(null)

    /** O item da transação de cartão [paymentId] do provedor, com a nossa referência da [authorization]. */
    fun cardItem(
        authorization: Authorization,
        paymentId: String,
        amount: String = authorization.amount,
        ourReference: String? = authorization.reference,
    ): ReconciliationItemDraft {
        val at = authorization.createdAt.plusSeconds(1)
        val transaction =
            ProviderTransaction(ProviderTransactionKind.CARD, paymentId, Money.of(amount), at, ourReference)
        val result = ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT
        val key =
            DivergenceKey.ofProvider(
                result,
                PaymentProviderCode(PROVIDER),
                null,
                ProviderTransactionKind.CARD,
                paymentId,
                at,
                ZoneOffset.UTC,
            )
        return ReconciliationItemDraft(UuidV7.generate(), result, key, ProviderTransactionKind.CARD, null, transaction)
    }

    /** Uma execução da porta que cobre (ou não) a vida da [authorization], com os [items]; devolve o id. */
    fun run(
        authorization: Authorization,
        items: List<ReconciliationItemDraft> = emptyList(),
        source: ReconciliationSource = ReconciliationSource.PROVIDER,
        covering: Boolean = true,
        provider: String = PROVIDER,
    ): UUID {
        val start =
            if (covering) {
                authorization.createdAt - Duration.ofHours(1)
            } else {
                authorization.createdAt + Duration.ofMinutes(1)
            }
        val end = authorization.reportExpiresAt + Duration.ofHours(1)
        val day = LocalDate.ofInstant(start, ZoneOffset.UTC)
        val request =
            ReconciliationRequest(
                PaymentProviderCode(provider),
                null,
                day,
                day,
                statementFormat = if (source == ReconciliationSource.STATEMENT) "default" else null,
            )
        val id = UuidV7.generate()
        store.add(
            ReconciliationRunDraft(
                id,
                request,
                source,
                ReconciliationWindow(start, end, start, end, ZoneOffset.UTC),
                items.size,
                0,
                0,
                items.size,
                Instant.now(),
                null,
            ),
            items,
        )
        return id
    }

    fun close(
        caller: HeldIntentTestSupport.Caller,
        authorization: CardAuthorizationId,
        run: Any?,
        reason: String = HeldIntentTestSupport.REASON,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse =
        held.post(
            caller,
            "$PATH/${authorization.value}/closure",
            mapOf("reconciliationRunId" to run, "reason" to reason),
            key,
            token,
        )

    fun confirm(
        caller: HeldIntentTestSupport.Caller,
        authorization: CardAuthorizationId,
        run: Any?,
        item: Any? = null,
        reason: String = HeldIntentTestSupport.REASON,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse =
        held.post(
            caller,
            "$PATH/${authorization.value}/confirmation",
            buildMap {
                put("reconciliationRunId", run)
                if (item != null) put("reconciliationItemId", item)
                put("reason", reason)
            },
            key,
            token,
        )

    /** Quantas resoluções a pré-autorização [id] tem. */
    fun resolutions(id: CardAuthorizationId): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.held_card_authorization_resolution WHERE authorization_id = :id")
            .param("id", id.value)
            .query(Long::class.java)
            .single()

    /** A situação e o código da falha da intenção [id]. */
    fun intentStatus(id: PaymentIntentId): Pair<String, String?> =
        jdbc
            .sql("SELECT status, failure_reason FROM payments.payment_intent WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }
            .single()

    companion object {
        const val PATH = "/api/v1/payments/held-card-authorizations"
        const val PROVIDER = "FAKE_PSP"
    }
}
