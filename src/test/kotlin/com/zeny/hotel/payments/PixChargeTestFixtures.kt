package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.MutableClock
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * As cobranças Pix dos testes da verificação pela consulta (D4 a D6 da E02 do M7): iniciadas pela `PaymentsApi`, com
 * destino de teste, enviadas ao `FAKE_PSP` (WireMock) quando o teste pede, e as leituras da cadência, das divergências
 * e das publicações. O banco é compartilhado: [parkAllChecks] tira da vez as cobranças de outros testes antes de um
 * teste que roda o job.
 */
class PixChargeTestFixtures(
    private val payments: PaymentsApi,
    private val jdbc: JdbcClient,
    private val clock: MutableClock,
) {
    fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Iniciada e ainda não enviada (o pedido da criação `PENDING`, sem a marca). */
    fun started(expiresIn: Duration = Duration.ofMinutes(30)): PixChargeView =
        payments.startPixCharge(
            PixChargeRequest(
                PaymentIntentFixtures.PURPOSE,
                PaymentTarget("test.target", UuidV7.generate()),
                Money.of(AMOUNT),
                expiresIn,
            ),
        )

    /** Iniciada e enviada ao `FAKE_PSP` (o pedido `SENT`); o registro de pedidos servidos fica limpo. */
    fun sent(expiresIn: Duration = Duration.ofMinutes(30)): PixChargeView {
        val started = started(expiresIn)
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT)
        val sent = payments.sendPixCharge(started.intentId)
        sent.requestStatus shouldBe PixChargeRequestStatus.SENT
        FakePspServed.clear()
        return sent
    }

    /** A consulta da cobrança [txid] responde paga em [paidAmount], com um `endToEndId` novo, depois de [delayMs]. */
    fun stubPaid(
        txid: String,
        delayMs: Int = 0,
        paidAmount: String = AMOUNT,
    ) {
        val payment = FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), txid, paidAmount)
        FakePspServed.stub(
            "GET",
            chargePath(txid),
            OK,
            FakePspTestServer.charge(txid, "CONCLUIDA", AMOUNT, "[$payment]"),
            delayMs,
        )
    }

    /** A consulta da cobrança [txid] responde ativa (sem pagamento). */
    fun stubActive(txid: String) {
        FakePspServed.stub("GET", chargePath(txid), OK, FakePspTestServer.charge(txid, "ATIVA", AMOUNT))
    }

    /** A consulta da cobrança [txid] responde `404`: a cobrança não existe no provedor. */
    fun stubNotFound(txid: String) {
        FakePspServed.stub("GET", chargePath(txid), NOT_FOUND, """{"title":"Cobrança não encontrada"}""")
    }

    fun queries(txid: String): Int = FakePspServed.count("GET", chargePath(txid))

    fun creations(txid: String): Int = FakePspServed.count("PUT", chargePath(txid))

    /** Tira da vez do job todas as cobranças do banco (as de outros testes), sem aviso pendente. */
    fun parkAllChecks() {
        jdbc
            .sql("UPDATE payments.pix_charge_check SET next_check_at = :far, requested_at = NULL")
            .param("far", Timestamp.from(now() + Duration.ofDays(FAR_DAYS)))
            .update()
    }

    /** Põe a verificação da intenção [id] devida em [at]. */
    fun dueAt(
        id: PaymentIntentId,
        at: Instant = now(),
    ) {
        jdbc
            .sql("UPDATE payments.pix_charge_check SET next_check_at = :at WHERE intent_id = :id")
            .param("at", Timestamp.from(at))
            .param("id", id.value)
            .update()
    }

    /** Marca o aviso do webhook na intenção [id] em [at], como o `PixWebhooks` faz. */
    fun markRequested(
        id: PaymentIntentId,
        at: Instant = now(),
    ) {
        jdbc
            .sql("UPDATE payments.pix_charge_check SET requested_at = :at, next_check_at = :at WHERE intent_id = :id")
            .param("at", Timestamp.from(at))
            .param("id", id.value)
            .update()
    }

    /** O pedido da criação da cobrança da intenção [id]. */
    fun requestId(id: PaymentIntentId): UUID =
        jdbc
            .sql(
                "SELECT id FROM payments.provider_request WHERE payment_intent_id = :id " +
                    "AND operation = 'CREATE_PIX_CHARGE'",
            ).param("id", id.value)
            .query(UUID::class.java)
            .single()

    /** Muda à força a situação do pedido da intenção [id] (o banco aceita só as transições da D1). */
    fun setRequest(
        id: PaymentIntentId,
        change: String,
    ) {
        jdbc
            .sql("UPDATE payments.provider_request SET $change WHERE payment_intent_id = :id")
            .param("id", id.value)
            .update() shouldBe 1
    }

    fun status(id: PaymentIntentId): PaymentIntentStatus =
        jdbc
            .sql("SELECT status FROM payments.payment_intent WHERE id = :id")
            .param("id", id.value)
            .query { rs, _ -> PaymentIntentStatus.valueOf(rs.getString(1)) }
            .single()

    data class CheckRow(
        val nextCheckAt: Instant,
        val checks: Int,
        val requestedAt: Instant?,
    )

    fun checkRow(id: PaymentIntentId): CheckRow =
        jdbc
            .sql("SELECT next_check_at, checks, requested_at FROM payments.pix_charge_check WHERE intent_id = :id")
            .param("id", id.value)
            .query { rs, _ ->
                CheckRow(
                    rs.getTimestamp("next_check_at").toInstant(),
                    rs.getInt("checks"),
                    rs.getTimestamp("requested_at")?.toInstant(),
                )
            }.single()

    fun succeededPublications(id: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", PaymentSucceeded::class.java.name)
            .param("intent", "%${id.value}%")
            .query(Int::class.java)
            .single()

    fun discrepancyKinds(id: PaymentIntentId): List<String> =
        jdbc
            .sql("SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :id ORDER BY observed_at")
            .param("id", id.value)
            .query { rs, _ -> rs.getString(1) }
            .list()

    companion object {
        const val AMOUNT = "150.00"
        const val OK = 200
        const val NOT_FOUND = 404
        private const val FAR_DAYS = 3650L

        fun chargePath(txid: String) = PaymentRequestSendFixtures.chargePath(txid)
    }
}
