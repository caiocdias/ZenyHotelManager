package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRefundOrders
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.RefundCheckStore
import com.zeny.hotel.payments.application.TefRefundStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A devolução de um Pix recebido pela [PaymentsApi] (D1 da E16 do M7) contra o `FAKE_PSP` no WireMock, com o relógio
 * da aplicação controlado: pedir (a devolução, a cadência da verificação e o pedido ao provedor, na transação de quem
 * chama), enviar (um `PUT` com a referência e o valor da devolução, uma vez só) e ler; as devoluções parciais até o
 * total e além, inclusive simultâneas; a intenção que não pode ser devolvida, com o código de cada caso e nada
 * gravado nem enviado; o provedor fora do ar no envio; o envio dentro de transação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans da devolução e do envio montado à mão
class PaymentRefundOrdersTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val clock: MutableClock,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val checks: RefundCheckStore,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val providers: PaymentProviders,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val audit: AuditContext,
    @Autowired requestStore: PaymentProviderRequestStore,
    @Autowired integrated: IntegratedPaymentProviders,
    @Autowired recorder: PaymentRequestRecorder,
    @Autowired refundStore: PaymentRefundStore,
    @Autowired integrationLog: PaymentIntegrationLog,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val tefRefunds: TefRefundStore,
) : FakePspIntegrationTest() {
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)
    private val senders =
        PaymentRequestSenders(
            requestStore,
            connections,
            integrated,
            recorder,
            intents,
            refundStore,
            integrationLog,
            clock,
            properties,
        )

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `request and send of a confirmed pix make one PUT with the reference and the amount of the refund`() {
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val intent = intent(PaymentIntentStatus.SUCCEEDED, endToEndId = endToEndId)
        val now = now()

        val requested = payments.requestRefund(intent, Money.of("40.00"))

        requested.intentId shouldBe intent
        requested.amount shouldBe Money.of("40.00")
        requested.status shouldBe RefundStatus.REQUESTED
        requested.requestStatus shouldBe RefundRequestStatus.PENDING
        requested.failureCode shouldBe null
        requested.requestedAt shouldBe now
        requested.settledAt shouldBe null
        checkRow(requested.refundId) shouldBe (now + Duration.ofSeconds(30) to 0)
        val reference = referenceOf(requested.refundId)
        val path = "${FakePspTestServer.BASE_PATH}/pix/$endToEndId/devolucao/$reference"
        FakePspTestServer.stubRefund(
            endToEndId,
            reference,
            FakePspTestServer.refund(reference, RETURN_ID, "40.00", "EM_PROCESSAMENTO"),
        )

        val sent = payments.sendRefund(requested.refundId)

        sent shouldBe requested.copy(requestStatus = RefundRequestStatus.SENT)
        payments.refund(requested.refundId) shouldBe sent
        FakePspServed.count("PUT", path) shouldBe 1
        FakePspTestServer.server
            .findAll(putRequestedFor(urlEqualTo(path)))
            .single()
            .bodyAsString shouldContain "\"valor\":\"40.00\""

        payments.sendRefund(requested.refundId) shouldBe sent

        FakePspServed.count("PUT", path) shouldBe 1
        val trail = trails.trail(ORDER_ACTION, requested.refundId).single()
        trail.entityType shouldBe "payments.refund"
        checkNotNull(trail.after) shouldContain "\"REQUESTED\""
        trail.after shouldNotContain reference
    }

    @Test
    fun `an unknown refund has no view`() {
        payments.refund(UuidV7.generate()) shouldBe null
    }

    @Test
    fun `partial refunds pass up to the total, one above the available is refused, and a failed one frees it`() {
        val intent = intent(PaymentIntentStatus.SUCCEEDED, amount = "100.00")

        payments.requestRefund(intent, Money.of("30.00")).status shouldBe RefundStatus.REQUESTED
        val rest = payments.requestRefund(intent, Money.of("70.00"))
        shouldThrow<BusinessRuleException> { payments.requestRefund(intent, Money.of("0.01")) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED

        refunds.fail(rest.refundId, "PROVIDER_NOT_DONE", now())
        payments.requestRefund(intent, Money.of("70.00")).status shouldBe RefundStatus.REQUESTED
        rowsOf(intent) shouldBe Rows(refunds = 3, checks = 3, requests = 3)
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `two simultaneous refunds that together pass the available give one refund and one 422`() {
        val intent = intent(PaymentIntentStatus.SUCCEEDED, amount = "100.00")
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            runCatching { payments.requestRefund(intent, Money.of("60.00")) }
                        },
                    )
                }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        outcomes.filter { it.isSuccess } shouldHaveSize 1
        val refused = outcomes.single { it.isFailure }.exceptionOrNull()
        (refused as BusinessRuleException).code shouldBe PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED
        rowsOf(intent) shouldBe Rows(refunds = 1, checks = 1, requests = 1)
    }

    @Test
    fun `an intent that cannot be refunded is refused with its code, with nothing recorded nor sent`() {
        val cases =
            listOf(
                Triple("MANUAL", manualIntent(), PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED),
                Triple(
                    "confirmada sem endToEndId",
                    intent(PaymentIntentStatus.SUCCEEDED, endToEndId = null),
                    PaymentsErrorCodes.PAYMENT_REFUND_NOT_SUPPORTED,
                ),
                Triple(
                    "pendente",
                    intent(PaymentIntentStatus.PENDING),
                    PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED,
                ),
                Triple(
                    "recusada",
                    intent(PaymentIntentStatus.FAILED),
                    PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED,
                ),
                Triple(
                    "vencida",
                    intent(PaymentIntentStatus.EXPIRED),
                    PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED,
                ),
            )
        val confirmed = intent(PaymentIntentStatus.SUCCEEDED)
        val pending = intent(PaymentIntentStatus.PENDING)

        assertSoftly {
            cases.forEach { (name, id, code) -> withClue(name) { refusedWith(id, code) } }
            withClue("provedor desligado, com credencial") {
                jdbc.sql("UPDATE payments.provider_settings SET enabled = FALSE WHERE code = 'FAKE_PSP'").update()
                refusedWith(confirmed, PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED)
                // A ordem das recusas: a intenção não confirmada vem antes do provedor sem conexão.
                refusedWith(pending, PaymentsErrorCodes.PAYMENT_REFUND_INTENT_NOT_CONFIRMED)
            }
            withClue("provedor sem credencial") {
                jdbc.resetFakePspSettings()
                refusedWith(confirmed, PaymentsErrorCodes.PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED)
            }
        }
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `an unknown intent is a programming error`() {
        shouldThrow<IllegalArgumentException> {
            payments.requestRefund(PaymentIntentId(UuidV7.generate()), Money.of("1.00"))
        }
    }

    @Test
    fun `with the provider refusing connections the send keeps the refund requested with the request pending`() {
        val intent = intent(PaymentIntentStatus.SUCCEEDED)
        val requested = payments.requestRefund(intent, Money.of("10.00"))
        val refusing =
            PaymentRefundOrders(
                intents,
                refunds,
                checks,
                requests,
                senders.withAdapterConnections(senders.refusingConnections()),
                providers,
                connections,
                properties,
                tefRefunds,
                audit,
            )

        val view = refusing.send(requested.refundId)

        view.status shouldBe RefundStatus.REQUESTED
        view.requestStatus shouldBe RefundRequestStatus.PENDING
        payments.refund(requested.refundId) shouldBe view
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `the send refuses an active transaction`() {
        val intent = intent(PaymentIntentStatus.SUCCEEDED)
        val requested = payments.requestRefund(intent, Money.of("10.00"))

        shouldThrow<IllegalStateException> { transactions.execute { payments.sendRefund(requested.refundId) } }

        FakePspServed.total() shouldBe 0
        payments.refund(requested.refundId)?.requestStatus shouldBe RefundRequestStatus.PENDING
    }

    private fun refusedWith(
        intent: PaymentIntentId,
        code: com.zeny.hotel.shared.ErrorCode,
    ) {
        shouldThrow<BusinessRuleException> { payments.requestRefund(intent, Money.of("1.00")) }.code shouldBe code
        rowsOf(intent) shouldBe Rows(refunds = 0, checks = 0, requests = 0)
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Uma intenção do `FAKE_PSP` de [amount] na [status]; a confirmada, com o [endToEndId] (ou sem ele). */
    private fun intent(
        status: PaymentIntentStatus,
        amount: String = "150.00",
        endToEndId: String? = PaymentIntentFixtures.endToEndId(),
    ): PaymentIntentId =
        checkNotNull(
            transactions.execute {
                val now = now()
                // A vencida nasce com a validade já passada; as outras, com um dia pela frente.
                val createdAt = if (status == PaymentIntentStatus.EXPIRED) now - Duration.ofHours(2) else now
                val expiresAt = if (status == PaymentIntentStatus.EXPIRED) now - Duration.ofHours(1) else now.plus(DAY)
                val created =
                    PaymentIntent.start(
                        PaymentIntentFixtures.PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of(amount),
                        FAKE_PSP,
                        null,
                        createdAt,
                        expiresAt,
                    )
                val reference = PaymentIdentifiers.newServerReference()
                created.markPending(reference)
                when (status) {
                    PaymentIntentStatus.PENDING -> Unit
                    PaymentIntentStatus.SUCCEEDED -> created.markSucceeded(reference, now, endToEndId)
                    PaymentIntentStatus.FAILED -> created.markFailed("PROVIDER_REJECTED", now)
                    PaymentIntentStatus.EXPIRED -> created.expire(now)
                }
                intents.add(created)
                intents.flush()
                created.id
            },
        )

    /** Uma intenção `MANUAL`, confirmada na hora. */
    private fun manualIntent(): PaymentIntentId =
        checkNotNull(
            transactions.execute {
                payments
                    .start(
                        NewPaymentIntent(
                            PaymentIntentFixtures.PURPOSE,
                            PaymentTarget("test.target", UuidV7.generate()),
                            Money.of("150.00"),
                            PaymentProviderCode.MANUAL,
                            "AUT1",
                        ),
                    ).id
            },
        )

    private fun referenceOf(refundId: UUID): String =
        jdbc
            .sql("SELECT reference FROM payments.refund WHERE id = :id")
            .param("id", refundId)
            .query(String::class.java)
            .single()

    private fun checkRow(refundId: UUID): Pair<Instant, Int> =
        jdbc
            .sql("SELECT next_check_at, checks FROM payments.refund_check WHERE refund_id = :id")
            .param("id", refundId)
            .query { rs, _ -> rs.getTimestamp("next_check_at").toInstant() to rs.getInt("checks") }
            .single()

    /** Quantas devoluções, linhas de cadência e pedidos ao provedor a intenção tem. */
    private data class Rows(
        val refunds: Int,
        val checks: Int,
        val requests: Int,
    )

    private fun rowsOf(intent: PaymentIntentId): Rows =
        jdbc
            .sql(
                """
                SELECT (SELECT count(*) FROM payments.refund WHERE intent_id = :intent) AS refunds,
                       (SELECT count(*) FROM payments.refund_check c JOIN payments.refund r ON r.id = c.refund_id
                         WHERE r.intent_id = :intent) AS checks,
                       (SELECT count(*) FROM payments.provider_request WHERE payment_intent_id = :intent) AS requests
                """.trimIndent(),
            ).param("intent", intent.value)
            .query { rs, _ -> Rows(rs.getInt("refunds"), rs.getInt("checks"), rs.getInt("requests")) }
            .single()

    private companion object {
        const val ORDER_ACTION = "payments.refund.order"
        const val RETURN_ID = "D12345678202611211100orderrefund"
        val DAY: Duration = Duration.ofDays(1)
        const val TIMEOUT_SECONDS = 30L
    }
}
