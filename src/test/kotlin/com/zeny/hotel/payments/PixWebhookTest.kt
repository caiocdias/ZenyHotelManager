package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.PaymentConfirmations
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixChargeProvider
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.application.PixPayment
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O webhook Pix (D5 da E02 do M7) como gatilho autenticado da consulta que confirma (D4): com o segredo certo, `204`,
 * e a verificação (síncrona no teste) consulta o `FAKE_PSP` e confirma a intenção uma única vez; repetido, nada é
 * consultado; txids repetidos no corpo, uma consulta; o aviso tardio de cobrança `EXPIRED` dentro da janela vira
 * divergência `PAID_AFTER_EXPIRY`, fora dela (ou já com a divergência) nada é consultado; o aviso que chega durante uma
 * verificação não se perde; o copia-e-cola fora do padrão não impede a confirmação.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans da cobrança, do webhook e do apoio
class PixWebhookTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val clock: MutableClock,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val charges: PixChargeStore,
    @Autowired private val confirmations: PaymentConfirmations,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val transactionManager: PlatformTransactionManager,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val transactions = TransactionTemplate(transactionManager)
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `the right secret answers 204 and the check confirms the paid charge once, and a repeat queries nothing`() {
        val charge = sentCharge()
        stubPaid(charge.txid)

        val response = mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid))

        response.status shouldBe NO_CONTENT
        response.contentAsString.shouldBeEmpty()
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.SUCCEEDED
        succeededPublications(charge.intentId) shouldBe 1
        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        val check = checkRow(charge.intentId)
        check.checks shouldBe 1
        check.requestedAt shouldBe null
        // A verificação roda sem o contexto de segurança da requisição (como na thread do pool): ator sistema.
        confirmTrailUsers(charge.intentId) shouldBe listOf(null)

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        succeededPublications(charge.intentId) shouldBe 1
        checkRow(charge.intentId).checks shouldBe 1
    }

    @Test
    fun `a txid repeated in the body is queried once, and a still active charge stays pending`() {
        val charge = sentCharge()
        FakePspServed.stub("GET", chargePath(charge.txid), OK, FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT))

        val response = mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid, charge.txid, charge.txid))

        response.status shouldBe NO_CONTENT
        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        val check = checkRow(charge.intentId)
        check.checks shouldBe 1
        check.requestedAt shouldBe null
        check.nextCheckAt shouldBe now() + Duration.ofSeconds(30)
        succeededPublications(charge.intentId) shouldBe 0
    }

    @Test
    fun `a paid charge whose copy-and-paste is outside the pattern is still confirmed`() {
        val charge = sentCharge()
        val paid =
            FakePspTestServer
                .charge(charge.txid, "CONCLUIDA", AMOUNT, "[${payment(charge.txid)}]")
                .replace("00020126-copia-e-cola", "00020126-cópia-e-cola")
        FakePspServed.stub("GET", chargePath(charge.txid), OK, paid)

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.SUCCEEDED
        succeededPublications(charge.intentId) shouldBe 1
    }

    @Test
    fun `a late notice of an expired charge paid at the provider records PAID_AFTER_EXPIRY once, without event`() {
        val charge = sentCharge(Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expire(charge.intentId)
        stubPaid(charge.txid)

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.EXPIRED
        discrepancyKinds(charge.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
        succeededPublications(charge.intentId) shouldBe 0
        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        checkRow(charge.intentId).requestedAt shouldBe null

        // Já com a divergência gravada, outro aviso não consulta de novo.
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        discrepancyKinds(charge.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
    }

    @Test
    fun `a late notice marked again after the discrepancy is cleared without a second query or row`() {
        val charge = sentCharge(Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expire(charge.intentId)
        stubPaid(charge.txid)
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT
        discrepancyKinds(charge.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
        // Um segundo aviso marcado antes de a divergência existir (corrida com o primeiro), atendido depois dela.
        markRequested(charge.intentId, now())

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        discrepancyKinds(charge.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
        checkRow(charge.intentId).requestedAt shouldBe null
    }

    @Test
    fun `two simultaneous checks of a late paid notice record one discrepancy`() {
        val sent = sentCharge(Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expire(sent.intentId)
        markRequested(sent.intentId, now())
        val paid = PixPayment(PaymentIntentFixtures.endToEndId(), Money.of(AMOUNT), now() - Duration.ofSeconds(90))
        val barrier = CyclicBarrier(2)
        val provider =
            object : PixChargeProvider {
                override val code = FAKE_PSP

                override fun createCharge(charge: NewPixCharge) = error("não cria")

                override fun charge(
                    txid: String,
                    correlationRef: String,
                ): PixChargeStatus {
                    // As duas verificações consultam ao mesmo tempo e veem a mesma cobrança paga.
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    return PixChargeStatus(txid, PixChargeState.COMPLETED, Money.of(AMOUNT), null, paid)
                }
            }
        val racing = checksWith(provider)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes =
            try {
                List(2) { pool.submit(Callable { racing.check(sent.intentId) }) }
                    .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        outcomes shouldBe
            List(2) { PixCheckOutcome.Discrepancy(ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY) }
        discrepancyKinds(sent.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
        succeededPublications(sent.intentId) shouldBe 0
    }

    @Test
    fun `a notice of a pending charge held by a discrepancy queries nothing`() {
        val charge = sentCharge()
        FakePspServed.stub(
            "GET",
            chargePath(charge.txid),
            OK,
            FakePspTestServer.charge(
                charge.txid,
                "CONCLUIDA",
                AMOUNT,
                "[${FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), charge.txid, "149.99")}]",
            ),
        )
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT
        discrepancyKinds(charge.intentId) shouldBe listOf("AMOUNT_MISMATCH")

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        discrepancyKinds(charge.intentId) shouldBe listOf("AMOUNT_MISMATCH")
        checkRow(charge.intentId).requestedAt shouldBe null
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `a notice of a charge expired longer than the late notice window queries nothing`() {
        val charge = sentCharge(Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        expire(charge.intentId)
        clock.advance(Duration.ofDays(1) + Duration.ofSeconds(1))
        stubPaid(charge.txid)

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(charge.txid)).status shouldBe NO_CONTENT

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 0
        discrepancyKinds(charge.intentId) shouldBe emptyList()
        checkRow(charge.intentId).requestedAt shouldBe null
    }

    @Test
    fun `a notice that arrives during a check is kept for the next one`() {
        val sent = sentCharge()
        val earlier = now()
        markRequested(sent.intentId, earlier)
        val later = earlier + Duration.ofSeconds(1)
        val provider =
            object : PixChargeProvider {
                override val code = FAKE_PSP

                override fun createCharge(charge: NewPixCharge) = error("não cria")

                override fun charge(
                    txid: String,
                    correlationRef: String,
                ): PixChargeStatus {
                    // Um aviso novo chega enquanto a consulta está no ar.
                    clock.advance(Duration.ofSeconds(1))
                    markRequested(sent.intentId, later)
                    return PixChargeStatus(txid, PixChargeState.ACTIVE, Money.of(AMOUNT), null, null)
                }
            }
        checksWith(provider).check(sent.intentId) shouldBe PixCheckOutcome.StillPending

        val check = checkRow(sent.intentId)
        check.checks shouldBe 1
        check.requestedAt shouldBe later
    }

    /** A verificação com os beans do contexto, mas com o [provider] de teste no lugar do `FAKE_PSP`. */
    private fun checksWith(provider: PixChargeProvider) =
        PixChargeChecks(
            intents,
            charges,
            discrepancies,
            confirmations,
            expirations,
            PaymentProviders(emptyList(), listOf(provider)),
            properties,
            clock,
            transactionManager,
        )

    private fun confirmTrailUsers(id: PaymentIntentId): List<java.util.UUID?> =
        jdbc
            .sql(
                "SELECT user_id FROM audit.audit_entry WHERE action = 'payments.payment-intent.confirm' " +
                    "AND entity_id = :id",
            ).param("id", id.value.toString())
            .query { rs, _ -> rs.getObject("user_id", java.util.UUID::class.java) }
            .list()

    private fun sentCharge(expiresIn: Duration = Duration.ofMinutes(30)): PixChargeView {
        val started =
            payments.startPixCharge(
                PixChargeRequest(
                    PaymentIntentFixtures.PURPOSE,
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(AMOUNT),
                    expiresIn,
                ),
            )
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT)
        val sent = payments.sendPixCharge(started.intentId)
        sent.requestStatus shouldBe PixChargeRequestStatus.SENT
        FakePspServed.clear()
        return sent
    }

    private fun stubPaid(txid: String) {
        FakePspServed.stub(
            "GET",
            chargePath(txid),
            OK,
            FakePspTestServer.charge(txid, "CONCLUIDA", AMOUNT, "[${payment(txid)}]"),
        )
    }

    private fun payment(txid: String) = FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), txid, AMOUNT)

    private fun expire(id: PaymentIntentId) {
        transactions.execute {
            checkNotNull(intents.intentForUpdate(id)).expire(now())
            intents.flush()
        }
    }

    private fun markRequested(
        id: PaymentIntentId,
        at: Instant,
    ) {
        jdbc
            .sql("UPDATE payments.pix_charge_check SET requested_at = :at WHERE intent_id = :id")
            .param("at", java.sql.Timestamp.from(at))
            .param("id", id.value)
            .update()
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private data class CheckRow(
        val nextCheckAt: Instant,
        val checks: Int,
        val requestedAt: Instant?,
    )

    private fun checkRow(id: PaymentIntentId): CheckRow =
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

    private fun succeededPublications(id: PaymentIntentId): Int =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :intent",
            ).param("type", PaymentSucceeded::class.java.name)
            .param("intent", "%${id.value}%")
            .query(Int::class.java)
            .single()

    private fun discrepancyKinds(id: PaymentIntentId): List<String> =
        jdbc
            .sql("SELECT kind FROM payments.confirmation_discrepancy WHERE intent_id = :id ORDER BY observed_at")
            .param("id", id.value)
            .query { rs, _ -> rs.getString(1) }
            .list()

    private companion object {
        const val AMOUNT = "150.00"
        const val OK = 200
        const val NO_CONTENT = 204
        const val TIMEOUT_SECONDS = 30L

        fun chargePath(txid: String) = PaymentRequestSendFixtures.chargePath(txid)
    }
}
