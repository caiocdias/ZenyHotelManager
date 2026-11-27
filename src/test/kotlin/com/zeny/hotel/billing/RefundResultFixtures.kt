package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundObservation
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.util.AopTestUtils
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Apoio dos testes do resultado da devolução na conta (E17 do M7, Task 2): pede o reembolso pela API, aplica o que o
 * provedor diz pelo `PaymentRefunds.apply` (o mesmo caminho do job de verificação do `payments`), espera o ouvinte
 * assíncrono e lê o pedido, as linhas de reembolso e a trilha no banco. As chamadas diretas ao ouvinte vão sem o proxy
 * (o `@ApplicationModuleListener` é assíncrono), para a falha aparecer no teste.
 */
@Suppress("TooManyFunctions") // um passo por cenário
class RefundResultFixtures(
    val refunds: RefundRequestFixtures,
    private val jdbc: JdbcClient,
    private val provider: PaymentRefunds,
    listeners: RefundRequestListeners,
) {
    val billing: BillingTestSupport get() = refunds.billing

    /** O ouvinte sem o proxy assíncrono: roda na thread do teste, e a exceção aparece. */
    val listeners: RefundRequestListeners = AopTestUtils.getTargetObject(listeners)

    data class RequestRow(
        val status: String,
        val settledAt: Instant?,
        val failureCode: String?,
        val refundPaymentId: UUID?,
        val shiftId: UUID,
    )

    data class RefundLine(
        val id: UUID,
        val method: String,
        val amount: String,
        val deposit: Boolean,
        val reason: String?,
        val refundOfId: UUID?,
        val shiftId: UUID,
        val receivedBy: UUID,
        val approvalId: UUID?,
    )

    /** Pede, como [who], o reembolso de [amount] do recebimento [payment]; devolve o id do pedido (201). */
    fun ask(
        folio: UUID,
        payment: UUID,
        amount: String,
        who: RefundRequestFixtures.Requester,
    ): UUID {
        val response = refunds.request(folio, payment, amount, who.auth)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
        return with(billing) { response.expect(CREATED).uuid("id") }
    }

    fun refundIdOf(request: UUID): UUID =
        jdbc
            .sql("SELECT refund_id FROM billing.refund_request WHERE id = :id")
            .param("id", request)
            .query(UUID::class.java)
            .single()

    fun row(request: UUID): RequestRow =
        jdbc
            .sql(
                "SELECT status, settled_at, failure_code, refund_payment_id, requested_shift_id " +
                    "FROM billing.refund_request WHERE id = :id",
            ).param("id", request)
            .query { rs, _ ->
                RequestRow(
                    rs.getString(1),
                    rs.getObject(2, OffsetDateTime::class.java)?.toInstant(),
                    rs.getString(3),
                    rs.getObject(4, UUID::class.java),
                    rs.getObject(5, UUID::class.java),
                )
            }.single()

    /** O provedor confirma a devolução do pedido [request] (como o job); espera o ouvinte; a situação. */
    fun confirmByProvider(request: UUID): String {
        provider.apply(refundIdOf(request), RefundObservation.Refunded, Instant.now())
        return awaitListener(PaymentRefunded::class.java, refundIdOf(request))
    }

    /** O provedor recusa a devolução do pedido [request] (`NAO_REALIZADO`); espera o ouvinte; a situação. */
    fun refuseByProvider(request: UUID): String {
        provider.apply(refundIdOf(request), RefundObservation.NotDone(NOT_DONE), Instant.now())
        return awaitListener(PaymentRefundFailed::class.java, refundIdOf(request))
    }

    /** Espera a publicação de [type] da devolução [refund] terminar (concluída ou falha); a situação. */
    fun awaitListener(
        type: Class<*>,
        refund: UUID,
    ): String {
        var status: String? = null
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until {
            jdbc
                .sql(
                    "SELECT status FROM shared.event_publication " +
                        "WHERE event_type = :type AND serialized_event LIKE :refund",
                ).param("type", type.name)
                .param("refund", "%$refund%")
                .query(String::class.java)
                .list()
                .singleOrNull()
                ?.takeIf { it == "COMPLETED" || it == "FAILED" }
                ?.also { status = it } != null
        }
        return checkNotNull(status)
    }

    /** O evento que o `payments` publica quando a devolução do pedido [request] é confirmada. */
    fun refundedEventOf(
        request: UUID,
        amount: String? = null,
    ): PaymentRefunded {
        val origin = originOf(request)
        return PaymentRefunded(
            origin.intent,
            refundIdOf(request),
            "billing.folio-payment",
            "billing.folio",
            origin.folio,
            Money.of(amount ?: origin.amount),
            Money.of(amount ?: origin.amount),
            Instant.now().truncatedTo(ChronoUnit.MICROS),
        )
    }

    /** O evento que o `payments` publica quando a devolução do pedido [request] é recusada. */
    fun failedEventOf(request: UUID): PaymentRefundFailed {
        val origin = originOf(request)
        return PaymentRefundFailed(
            origin.intent,
            refundIdOf(request),
            "billing.folio-payment",
            "billing.folio",
            origin.folio,
            Money.of(origin.amount),
            NOT_DONE,
            Instant.now().truncatedTo(ChronoUnit.MICROS),
        )
    }

    private data class Origin(
        val intent: UUID,
        val folio: UUID,
        val amount: String,
    )

    private fun originOf(request: UUID): Origin =
        jdbc
            .sql(
                "SELECT p.payment_intent_id, r.folio_id, r.amount FROM billing.refund_request r " +
                    "JOIN billing.payment p ON p.id = r.payment_id WHERE r.id = :id",
            ).param("id", request)
            .query { rs, _ ->
                Origin(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3))
            }.single()

    fun refundLines(folio: UUID): List<RefundLine> =
        jdbc
            .sql(
                "SELECT id, method, amount, deposit, reason, refund_of_id, cashier_shift_id, received_by, " +
                    "approval_id " +
                    "FROM billing.payment WHERE folio_id = :id AND payment_type = 'REFUND' ORDER BY received_at, id",
            ).param("id", folio)
            .query { rs, _ ->
                RefundLine(
                    rs.getObject(1, UUID::class.java),
                    rs.getString(2),
                    rs.getBigDecimal(3).toPlainString(),
                    rs.getBoolean(4),
                    rs.getString(5),
                    rs.getObject(6, UUID::class.java),
                    rs.getObject(7, UUID::class.java),
                    rs.getObject(8, UUID::class.java),
                    rs.getObject(9, UUID::class.java),
                )
            }.list()

    /** O recebimento [payment] como a lista da conta o mostra (`refundedAmount` e `refundableAmount`). */
    fun view(
        folio: UUID,
        payment: UUID,
    ): JsonNode = billing.listAll("/api/v1/folios/$folio/payments").single { it["id"].asString() == payment.toString() }

    /** O turno aberto de [who]. */
    fun openShiftOf(who: RefundRequestFixtures.Requester): UUID =
        jdbc
            .sql("SELECT id FROM billing.cashier_shift WHERE operator_id = :id AND status = 'OPEN'")
            .param("id", who.user.id.value)
            .query(UUID::class.java)
            .single()

    fun closeShift(
        shift: UUID,
        auth: RequestPostProcessor,
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/cashier-shifts/$shift/close", auth, mapOf("counts" to emptyList<Any>()))

    /** O turno como quem confere os turnos o vê (o esperado sempre visível). */
    fun shift(id: UUID): JsonNode = with(billing) { call(GET, "/api/v1/cashier-shifts/$id", admin).expect(OK) }

    fun allocate(
        folio: UUID,
        request: Any,
        auth: RequestPostProcessor,
        idempotencyKey: String? = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/refund-requests/$request/allocate",
            auth,
            idempotencyKey = idempotencyKey,
        )

    fun auditActions(
        action: String,
        entityId: UUID,
    ): Long =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id = :entity")
            .param("action", action)
            .param("entity", entityId.toString())
            .query(Long::class.java)
            .single()

    companion object {
        const val OK = 200
        const val CREATED = 201
        const val NOT_DONE = "PROVIDER_NOT_DONE"
        const val TIMEOUT_SECONDS = 30L
    }
}
