package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.DivergenceKey
import com.zeny.hotel.payments.application.HeldReason
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationItemDraft
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationRunDraft
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.ReconciliationWindow
import com.zeny.hotel.payments.application.RecordedPayment
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.shared.APPROVAL_TOKEN_HEADER
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.asUser
import io.kotest.matchers.shouldBe
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Apoio dos testes da resolução das intenções seguras (E29 do M7): a intenção Pix segura (a `PENDING` com a
 * divergência que a segura), a execução da conciliação gravada com a janela e os itens que cada caso pede, os
 * operadores de cada permissão e a chamada do encerramento pela API.
 */
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um passo por cenário
class HeldIntentTestSupport(
    private val iam: IamTestSupport,
    private val mockMvc: MockMvc,
    private val jsonMapper: JsonMapper,
    private val jdbc: JdbcClient,
    private val store: ReconciliationStore,
    intents: PaymentIntentStore,
    transactions: TransactionTemplate,
    private val discrepancies: ConfirmationDiscrepancyStore,
    private val events: HeldIntentEvents,
) {
    val fixtures = PaymentIntentFixtures(intents, transactions, jdbc)

    /** O que a conciliação precisa saber de uma intenção. */
    data class Intent(
        val id: UUID,
        val provider: String,
        val txid: String,
        val amount: String,
        val createdAt: Instant,
        val expiresAt: Instant,
    )

    /** Quem chama a API numa sessão fixa (o token de aprovação fica ligado a ela). */
    class Caller(
        val user: TestUser,
        val sessionId: UUID = UuidV7.generate(),
    ) {
        val auth: RequestPostProcessor get() = asUser(user.id.value, sessionId)
    }

    fun intentOf(id: UUID): Intent =
        jdbc
            .sql(
                "SELECT provider, provider_reference, amount, created_at, expires_at FROM payments.payment_intent " +
                    "WHERE id = :id",
            ).param("id", id)
            .query { rs, _ ->
                Intent(
                    id,
                    rs.getString("provider"),
                    rs.getString("provider_reference"),
                    rs.getBigDecimal("amount").toPlainString(),
                    rs.getObject("created_at", java.time.OffsetDateTime::class.java).toInstant(),
                    rs.getObject("expires_at", java.time.OffsetDateTime::class.java).toInstant(),
                )
            }.single()

    /** Marca a intenção [id] como segura pelo [kind]; devolve a intenção. */
    fun hold(
        id: UUID,
        kind: ConfirmationDiscrepancyKind = ConfirmationDiscrepancyKind.AMOUNT_MISMATCH,
    ): Intent {
        val intent = intentOf(id)
        val observed = if (kind == ConfirmationDiscrepancyKind.AMOUNT_MISMATCH) "90.00" else intent.amount
        discrepancies.add(
            ConfirmationDiscrepancy.of(
                PaymentIntentId(id),
                kind,
                Money.of(observed),
                PaymentIntentFixtures.endToEndId(),
                Instant.now(),
            ),
        )
        return intent
    }

    /** Uma intenção Pix pendente do provedor de teste, segura pelo [kind]. */
    fun heldPix(
        amount: String = "100.00",
        kind: ConfirmationDiscrepancyKind = ConfirmationDiscrepancyKind.AMOUNT_MISMATCH,
    ): Intent = hold(fixtures.pending(amount).id.value, kind)

    fun item(
        intent: Intent,
        amount: String = intent.amount,
        endToEndId: String = PaymentIntentFixtures.endToEndId(),
        ourReference: String? = intent.txid,
        at: Instant = intent.createdAt.plusSeconds(1),
    ): ReconciliationItemDraft {
        val transaction =
            ProviderTransaction(ProviderTransactionKind.PIX, endToEndId, Money.of(amount), at, ourReference)
        val result = ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT
        val key =
            DivergenceKey.ofProvider(
                result,
                PaymentProviderCode(intent.provider),
                null,
                ProviderTransactionKind.PIX,
                endToEndId,
                at,
                ZoneOffset.UTC,
            )
        return ReconciliationItemDraft(UuidV7.generate(), result, key, ProviderTransactionKind.PIX, null, transaction)
    }

    /** Marca a operação de terminal da intenção [id] como segura pelo [reason] (o que a verificação grava). */
    fun holdTerminal(
        id: UUID,
        reason: HeldReason,
    ): Intent {
        jdbc
            .sql("UPDATE payments.terminal_operation SET held_reason = :reason WHERE intent_id = :id")
            .param("reason", reason.name)
            .param("id", id)
            .update() shouldBe 1
        return intentOf(id)
    }

    /** O item da transação de cartão [paymentId] do provedor, com a nossa referência da [intent] (Smart POS). */
    fun cardItem(
        intent: Intent,
        paymentId: String,
        amount: String = intent.amount,
        ourReference: String? = intent.txid,
        at: Instant = intent.createdAt.plusSeconds(1),
    ): ReconciliationItemDraft {
        val transaction =
            ProviderTransaction(ProviderTransactionKind.CARD, paymentId, Money.of(amount), at, ourReference)
        val result = ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT
        val key =
            DivergenceKey.ofProvider(
                result,
                PaymentProviderCode(intent.provider),
                null,
                ProviderTransactionKind.CARD,
                paymentId,
                at,
                ZoneOffset.UTC,
            )
        return ReconciliationItemDraft(UuidV7.generate(), result, key, ProviderTransactionKind.CARD, null, transaction)
    }

    /** Uma execução da porta do provedor sem itens, com a janela exata `[start, end)`. */
    fun runWindow(
        intent: Intent,
        start: Instant,
        end: Instant,
    ): UUID {
        val day = LocalDate.ofInstant(start, ZoneOffset.UTC)
        val id = UuidV7.generate()
        store.add(
            ReconciliationRunDraft(
                id,
                ReconciliationRequest(PaymentProviderCode(intent.provider), null, day, day, statementFormat = null),
                ReconciliationSource.PROVIDER,
                ReconciliationWindow(start, end, start, end, ZoneOffset.UTC),
                0,
                0,
                0,
                0,
                Instant.now(),
                null,
            ),
            emptyList(),
        )
        return id
    }

    /** O `endToEndId` que a divergência da intenção [id] observou (o dinheiro que chegou). */
    fun observedEndToEnd(id: UUID): String =
        jdbc
            .sql("SELECT observed_end_to_end_id FROM payments.confirmation_discrepancy WHERE intent_id = :id LIMIT 1")
            .param("id", id)
            .query(String::class.java)
            .single()

    /**
     * A execução que prova o encerramento da `AMOUNT_MISMATCH` (D5): traz a transação do `endToEndId` observado, com
     * outro valor (o dinheiro sem dono), que não paga a intenção.
     */
    fun closureRun(intent: Intent): UUID =
        run(intent, listOf(item(intent, amount = "90.00", endToEndId = observedEndToEnd(intent.id))))

    /** O item `MATCHED` da intenção [paid], que pagou com o [endToEndId] a transação do nosso `txid` de [held]. */
    fun matched(
        held: Intent,
        paid: UUID,
        endToEndId: String,
    ): ReconciliationItemDraft {
        val at = held.createdAt.plusSeconds(1)
        val amount = Money.of(held.amount)
        val transaction =
            ProviderTransaction(ProviderTransactionKind.PIX, endToEndId, amount, at, held.txid)
        val recorded =
            RecordedPayment(
                ProviderTransactionKind.PIX,
                endToEndId,
                paid,
                null,
                amount,
                at,
                null,
                null,
                tef = false,
                acquirerAssigned = true,
                alreadyReconciled = false,
            )
        return ReconciliationItemDraft(
            UuidV7.generate(),
            ReconciliationResult.MATCHED,
            null,
            ProviderTransactionKind.PIX,
            recorded,
            transaction,
        )
    }

    /** Uma execução gravada que cobre (ou não) a validade da [intent], com os [items]; devolve o id. */
    fun run(
        intent: Intent,
        items: List<ReconciliationItemDraft> = emptyList(),
        provider: String = intent.provider,
        source: ReconciliationSource = ReconciliationSource.PROVIDER,
        covering: Boolean = true,
    ): UUID {
        val start = if (covering) intent.createdAt - Duration.ofHours(1) else intent.createdAt + Duration.ofMinutes(5)
        val end = intent.expiresAt + Duration.ofHours(1)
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
                items.count { it.provider != null },
                0,
                items.count { it.result == ReconciliationResult.MATCHED },
                items.count { it.result != ReconciliationResult.MATCHED },
                Instant.now(),
                null,
            ),
            items,
        )
        return id
    }

    fun manager(): Caller = Caller(iam.createUserWith(grant(PaymentsPermissions.RECONCILIATION_MANAGE), resolve()))

    /** Só concilia (o Financeiro): sem a permissão de resolver. */
    fun finance(): Caller = Caller(iam.createUserWith(grant(PaymentsPermissions.RECONCILIATION_MANAGE)))

    /** Só a permissão sensível de resolver, sem a de conciliar. */
    fun resolverOnly(): Caller = Caller(iam.createUserWith(resolve()))

    /** Um superior que aprova: tem a permissão de resolver e um PIN. */
    fun approver(): Pair<TestUser, String> {
        val user = iam.createUserWith(resolve())
        val pin = (PIN_MIN..PIN_MAX).random().toString()
        iam.setPin(user, pin)
        return user to pin
    }

    /** Pede o token de aprovação do [required] (o problema `APPROVAL_REQUIRED`) a [approver], como [caller]. */
    fun approval(
        caller: Caller,
        required: tools.jackson.databind.JsonNode,
        approver: Pair<TestUser, String>,
    ): String {
        val response =
            iam.call(
                HttpMethod.POST,
                "/api/v1/auth/approvals",
                caller.auth,
                mapOf(
                    "action" to required["action"].asString(),
                    "permission" to required["permission"].asString(),
                    "resourceRef" to required["resourceRef"].asString(),
                    "approverLogin" to approver.first.login,
                    "approverPin" to approver.second,
                    "reason" to "Conferido com o extrato",
                ),
            )
        check(response.status == CREATED) { response.getContentAsString(Charsets.UTF_8) }
        return iam.json(response)["approvalToken"].asString()
    }

    fun close(
        caller: Caller,
        intent: UUID,
        run: Any?,
        reason: String = REASON,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse =
        post(
            caller,
            "$PATH/$intent/closure",
            mapOf(
                "reconciliationRunId" to run,
                "reason" to reason,
            ),
            key,
            token,
        )

    fun confirm(
        caller: Caller,
        intent: UUID,
        item: Any?,
        reason: String = REASON,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse =
        post(
            caller,
            "$PATH/$intent/confirmation",
            mapOf(
                "reconciliationItemId" to item,
                "reason" to reason,
            ),
            key,
            token,
        )

    /** A resolução da intenção segura já final (E40 do M7): `POST …/final-held-intents/{id}/settlement`. */
    fun settle(
        caller: Caller,
        intent: UUID,
        reason: String = REASON,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse = post(caller, "$FINAL_PATH/$intent/settlement", mapOf("reason" to reason), key, token)

    /** Quantas resoluções da E40 a intenção [id] tem. */
    fun settlements(id: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.held_intent_settlement WHERE intent_id = :id")
            .param("id", id)
            .query(Long::class.java)
            .single()

    fun post(
        caller: Caller,
        path: String,
        body: Any,
        key: String? = UuidV7.generate().toString(),
        token: String? = null,
    ): MockHttpServletResponse =
        mockMvc
            .request(HttpMethod.POST, path) {
                with(caller.auth)
                if (key != null) header("Idempotency-Key", key)
                if (token != null) header(APPROVAL_TOKEN_HEADER, token)
                contentType = MediaType.APPLICATION_JSON
                content = jsonMapper.writeValueAsString(body)
            }.andReturn()
            .response

    fun get(
        caller: Caller,
        path: String,
    ): MockHttpServletResponse =
        mockMvc
            .request(HttpMethod.GET, path) { with(caller.auth) }
            .andReturn()
            .response

    fun status(id: UUID): String =
        jdbc
            .sql("SELECT status FROM payments.payment_intent WHERE id = :id")
            .param("id", id)
            .query(String::class.java)
            .single()

    /** O instante da confirmação da intenção [id]. */
    fun succeededAt(id: UUID): Instant =
        jdbc
            .sql("SELECT succeeded_at FROM payments.payment_intent WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> rs.getObject(1, java.time.OffsetDateTime::class.java).toInstant() }
            .single()

    /** O `endToEndId` gravado na intenção [id]. */
    fun endToEndId(id: UUID): String? =
        jdbc
            .sql("SELECT end_to_end_id FROM payments.payment_intent WHERE id = :id")
            .param("id", id)
            .query(String::class.java)
            .optional()
            .orElse(null)

    fun resolutions(id: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.held_intent_resolution WHERE intent_id = :id")
            .param("id", id)
            .query(Long::class.java)
            .single()

    /** Quantos `PaymentFailed` da intenção [id] saíram depois do commit. */
    fun failedEvents(id: UUID): Long = events.failed.count { it == id }.toLong()

    /** Quantos `PaymentSucceeded` da intenção [id] saíram depois do commit. */
    fun succeededEvents(id: UUID): Long = events.succeeded.count { it == id }.toLong()

    private fun resolve() = grant(PaymentsPermissions.HELD_INTENTS_RESOLVE)

    private fun grant(code: com.zeny.hotel.shared.PermissionCode) =
        TestGrant(PaymentsPermissions.permissions.single { it.code == code }, PermissionScope.ALL)

    companion object {
        const val PATH = "/api/v1/payments/held-intents"
        const val FINAL_PATH = "/api/v1/payments/final-held-intents"
        const val REASON = "Conferido no extrato do provedor"
        private const val CREATED = 201
        private const val PIN_MIN = 1000
        private const val PIN_MAX = 9999
    }
}

/** Guarda os `PaymentFailed` entregues depois do commit, para os testes contarem quantos saíram por intenção. */
@TestConfiguration(proxyBeanMethods = false)
class HeldIntentEvents {
    val failed = CopyOnWriteArrayList<UUID>()

    @TransactionalEventListener
    fun on(event: PaymentFailed) {
        failed += event.intentId
    }

    val succeeded = CopyOnWriteArrayList<UUID>()

    @TransactionalEventListener
    fun on(event: PaymentSucceeded) {
        succeeded += event.intentId
    }
}
