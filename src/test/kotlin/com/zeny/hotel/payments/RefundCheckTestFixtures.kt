package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentRefundStatus
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.matchers.shouldBe
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * As devoluções dos testes da verificação pela consulta (D4 a D6 da E16 do M7): pedidas pela `PaymentsApi` de uma
 * intenção do `FAKE_PSP` confirmada, enviadas ao WireMock quando o teste pede, e as leituras da cadência, do pedido e
 * das publicações. O banco é compartilhado: [parkAllChecks] tira da vez as devoluções de outros testes.
 */
@Suppress("LongParameterList") // as portas do apoio
class RefundCheckTestFixtures(
    private val payments: PaymentsApi,
    private val intents: PaymentIntentStore,
    private val transactions: TransactionTemplate,
    private val jdbc: JdbcClient,
    private val clock: MutableClock,
    private val events: RefundEvents,
) {
    /** Uma devolução pedida: a referência (o id dela no provedor), o `endToEndId` e a intenção. */
    data class Refund(
        val id: UUID,
        val intentId: PaymentIntentId,
        val reference: String,
        val endToEndId: String,
        val amount: String,
    ) {
        val path: String get() = "${FakePspTestServer.BASE_PATH}/pix/$endToEndId/devolucao/$reference"
    }

    fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Uma intenção do `FAKE_PSP` confirmada de [amount], com o `endToEndId`. */
    fun confirmedIntent(amount: String = AMOUNT): Pair<PaymentIntentId, String> {
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val id =
            checkNotNull(
                transactions.execute {
                    val now = now()
                    val created =
                        PaymentIntent.start(
                            PaymentIntentFixtures.PURPOSE,
                            PaymentTarget("test.target", UuidV7.generate()),
                            Money.of(amount),
                            FAKE_PSP,
                            null,
                            now,
                            now + Duration.ofDays(1),
                        )
                    val reference = PaymentIdentifiers.newServerReference()
                    created.markPending(reference)
                    created.markSucceeded(reference, now, endToEndId)
                    intents.add(created)
                    intents.flush()
                    created.id
                },
            )
        return id to endToEndId
    }

    /** Pedida pela `PaymentsApi` (a devolução, a cadência e o pedido `PENDING`), de [amount] de uma intenção nova. */
    fun requested(
        amount: String = AMOUNT,
        intentAmount: String = AMOUNT,
    ): Refund {
        val (intent, endToEndId) = confirmedIntent(intentAmount)
        return requestedOf(intent, endToEndId, amount)
    }

    fun requestedOf(
        intent: PaymentIntentId,
        endToEndId: String,
        amount: String = AMOUNT,
    ): Refund {
        val view = payments.requestRefund(intent, Money.of(amount))
        val reference =
            jdbc
                .sql("SELECT reference FROM payments.refund WHERE id = :id")
                .param("id", view.refundId)
                .query(String::class.java)
                .single()
        return Refund(view.refundId, intent, reference, endToEndId, amount)
    }

    /** Pedida e enviada ao `FAKE_PSP` (o pedido `SENT`, a devolução em processamento); servidos zerados. */
    fun sent(amount: String = AMOUNT): Refund {
        val refund = requested(amount)
        FakePspTestServer.stubRefund(
            refund.endToEndId,
            refund.reference,
            FakePspTestServer.refund(refund.reference, RETURN_ID, amount, "EM_PROCESSAMENTO"),
        )
        payments.sendRefund(refund.id).requestStatus shouldBe RefundRequestStatus.SENT
        FakePspServed.clear()
        return refund
    }

    /** A consulta da devolução responde [status], com o id, o `rtrId` e o valor dados (os da devolução por padrão). */
    fun stubStatus(
        refund: Refund,
        status: String,
        refundId: String = refund.reference,
        returnId: String = RETURN_ID,
        amount: String = refund.amount,
        extra: String = "",
    ) {
        val body = FakePspTestServer.refund(refundId, returnId, amount, status)
        FakePspServed.stub("GET", refund.path, OK, if (extra.isEmpty()) body else body.dropLast(1) + extra + "}")
    }

    fun queries(refund: Refund): Int = FakePspServed.count("GET", refund.path)

    fun writes(refund: Refund): Int = FakePspServed.count("PUT", refund.path)

    /** Desliga o `FAKE_PSP` (sem conexão vigente), sem apagar a credencial. */
    fun disconnect() {
        jdbc.sql("UPDATE payments.provider_settings SET enabled = FALSE WHERE code = 'FAKE_PSP'").update()
    }

    /** Muda à força o pedido da devolução (o banco aceita só as transições da D1). */
    fun setRequest(
        refund: Refund,
        change: String,
    ) {
        jdbc
            .sql("UPDATE payments.provider_request SET $change WHERE refund_id = :id")
            .param("id", refund.id)
            .update() shouldBe 1
    }

    /** O pedido `FAILED` (parado à espera do `retry` ou do `dismiss`), com ou sem a marca de escrita em curso. */
    fun failRequest(
        refund: Refund,
        mark: String? = null,
    ) = setRequest(
        refund,
        "status = 'FAILED', last_failure = 'UNKNOWN_OUTCOME'" +
            (mark?.let { ", in_flight = TRUE, claimed_environment = '$it'" }.orEmpty()),
    )

    /** O pedido `DISMISSED`, passando por `FAILED` como o banco exige, com ou sem a marca. */
    fun dismissRequest(
        refund: Refund,
        mark: String? = null,
    ) {
        failRequest(refund, mark)
        setRequest(refund, "status = 'DISMISSED'")
    }

    /** O pedido pendente com a marca de escrita em curso no ambiente [environment] (sem tomada vigente). */
    fun markRequest(
        refund: Refund,
        environment: String = "HOMOLOGATION",
    ) = setRequest(refund, "in_flight = TRUE, claimed_environment = '$environment'")

    fun requestId(refund: Refund): UUID =
        jdbc
            .sql("SELECT id FROM payments.provider_request WHERE refund_id = :id")
            .param("id", refund.id)
            .query(UUID::class.java)
            .single()

    data class RequestRow(
        val status: String,
        val lastFailure: String?,
    )

    fun requestRow(refund: Refund): RequestRow =
        jdbc
            .sql("SELECT status, last_failure FROM payments.provider_request WHERE refund_id = :id")
            .param("id", refund.id)
            .query { rs, _ -> RequestRow(rs.getString("status"), rs.getString("last_failure")) }
            .single()

    data class RefundRow(
        val status: PaymentRefundStatus,
        val failureCode: String?,
    )

    fun row(refund: Refund): RefundRow =
        jdbc
            .sql("SELECT status, failure_code FROM payments.refund WHERE id = :id")
            .param("id", refund.id)
            .query { rs, _ -> RefundRow(PaymentRefundStatus.valueOf(rs.getString(1)), rs.getString(2)) }
            .single()

    data class CheckRow(
        val nextCheckAt: Instant,
        val checks: Int,
    )

    fun checkRow(refund: Refund): CheckRow =
        jdbc
            .sql("SELECT next_check_at, checks FROM payments.refund_check WHERE refund_id = :id")
            .param("id", refund.id)
            .query { rs, _ -> CheckRow(rs.getTimestamp("next_check_at").toInstant(), rs.getInt("checks")) }
            .single()

    /** Põe a verificação da devolução devida em [at]. */
    fun dueAt(
        refund: Refund,
        at: Instant = now(),
    ) {
        jdbc
            .sql("UPDATE payments.refund_check SET next_check_at = :at WHERE refund_id = :id")
            .param("at", Timestamp.from(at))
            .param("id", refund.id)
            .update()
    }

    /** Tira da vez do job todas as devoluções do banco (as de outros testes). */
    fun parkAllChecks() {
        jdbc
            .sql("UPDATE payments.refund_check SET next_check_at = :far")
            .param("far", Timestamp.from(now() + Duration.ofDays(FAR_DAYS)))
            .update()
    }

    /** Quantos [PaymentRefunded] a devolução publicou (depois do commit). */
    fun refunded(refund: Refund): Int = events.refundedCount(refund.id)

    /** Quantos [PaymentRefundFailed] a devolução publicou (depois do commit). */
    fun failed(refund: Refund): Int = events.failedCount(refund.id)

    companion object {
        val FAKE_PSP = PaymentProviderCode("FAKE_PSP")
        const val AMOUNT = "150.00"
        const val RETURN_ID = "D12345678202611261100checkrefund"
        const val OK = 200
        private const val FAR_DAYS = 3650L
    }
}

/** Guarda os eventos de devolução publicados, para os testes contarem (sem ouvinte de produção antes da E17). */
open class RefundEvents {
    private val refunded = CopyOnWriteArrayList<PaymentRefunded>()
    private val failed = CopyOnWriteArrayList<PaymentRefundFailed>()

    // Métodos (e não propriedades) porque o bean é um proxy: os campos ficam na instância de trás.
    open fun refundedCount(refundId: UUID): Int = refunded.count { it.refundId == refundId }

    open fun failedCount(refundId: UUID): Int = failed.count { it.refundId == refundId }

    @TransactionalEventListener
    open fun on(event: PaymentRefunded) {
        refunded += event
    }

    @TransactionalEventListener
    open fun on(event: PaymentRefundFailed) {
        failed += event
    }
}

@TestConfiguration(proxyBeanMethods = false)
class RefundEventsTestConfiguration {
    @Bean
    fun refundEvents() = RefundEvents()
}
