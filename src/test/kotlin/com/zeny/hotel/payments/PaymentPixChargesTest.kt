package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentPixCharges
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.DeviceSessionId
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A cobrança Pix pela [PaymentsApi] (D1 a D3 da E02 do M7) contra o `FAKE_PSP` no WireMock, com o relógio da
 * aplicação controlado: iniciar (intenção pendente criada pelo domínio, pedido enfileirado e cadência de verificação),
 * enviar (txid, copia-e-cola e validade), a recusa sem provedor Pix ou sem conexão, a validade fora da faixa, a
 * intenção que deixou de estar pendente antes do envio, a conciliação depois de um timeout e o copia-e-cola fora do
 * padrão. O copia-e-cola nunca vai ao log, à trilha nem a `toString`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.pix-provider=FAKE_PSP"])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans da cobrança e do apoio
class PaymentPixChargesTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val clock: MutableClock,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val charges: PixChargeStore,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val audit: AuditContext,
    @Autowired private val currentActor: CurrentActor,
    @Autowired private val providers: PaymentProviders,
) : FakePspIntegrationTest() {
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)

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
    fun `start and send through the FAKE_PSP give the txid, the copy-and-paste and the validity`(
        output: CapturedOutput,
    ) {
        val logStart = output.all.length
        val now = now()

        val started = payments.startPixCharge(request(expiresIn = Duration.ofMinutes(30)))

        started.status shouldBe PaymentIntentStatus.PENDING
        started.requestStatus shouldBe PixChargeRequestStatus.PENDING
        started.copyAndPaste shouldBe null
        started.amount shouldBe Money.of(AMOUNT)
        started.expiresAt shouldBe now + Duration.ofMinutes(30)
        val intent = payments.intent(started.intentId).shouldNotBeNull()
        intent.provider shouldBe FAKE_PSP
        intent.status shouldBe PaymentIntentStatus.PENDING
        intent.providerReference shouldBe started.txid
        intent.expiresAt shouldBe started.expiresAt
        val check = checkRow(started.intentId)
        check.nextCheckAt shouldBe now + Duration.ofSeconds(30)
        check.checks shouldBe 0
        check.requestedAt shouldBe null
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT, chargeBody(started.txid, COPY))

        val sent = payments.sendPixCharge(started.intentId)

        sent.txid shouldBe started.txid
        sent.copyAndPaste shouldBe COPY
        sent.expiresAt shouldBe started.expiresAt
        sent.status shouldBe PaymentIntentStatus.PENDING
        sent.requestStatus shouldBe PixChargeRequestStatus.SENT
        payments.pixCharge(started.intentId) shouldBe sent
        // A validade que resta da intenção, em segundos inteiros (a fração do relógio é descartada).
        FakePspTestServer.server
            .findAll(putRequestedFor(urlEqualTo(FakePspTestServer.BASE_PATH + "/cob/" + started.txid)))
            .single()
            .bodyAsString shouldContain Regex("\"expiracao\":(1799|1800)[,}]")
        sent.toString() shouldNotContain COPY
        trails.trail(START_ACTION, started.intentId).shouldNotBeEmpty()
        auditEntriesContaining(COPY) shouldBe 0
        output.all.substring(logStart) shouldNotContain COPY
    }

    @Test
    fun `an unknown intent has no pix charge`() {
        payments.pixCharge(PaymentIntentId(UuidV7.generate())) shouldBe null
    }

    @Test
    fun `without the connection of the selected provider the start is refused with PAYMENT_PIX_NOT_CONFIGURED`() {
        jdbc.resetFakePspSettings()
        val request = request()

        shouldThrow<BusinessRuleException> { payments.startPixCharge(request) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_PIX_NOT_CONFIGURED
        intentsOfTarget(request.target.id) shouldBe 0
    }

    @Test
    fun `without a selected pix provider the start is refused with PAYMENT_PIX_NOT_CONFIGURED`() {
        val unselected =
            PaymentPixCharges(
                intents,
                charges,
                requests,
                sender,
                PaymentProviders(emptyList(), emptyList()),
                connections,
                audit,
                currentActor,
                clock,
            )

        shouldThrow<BusinessRuleException> { unselected.start(request()) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_PIX_NOT_CONFIGURED
    }

    @Test
    fun `the first check comes after min-check-delay`() {
        val properties = PaymentsProperties(pix = PaymentsProperties.Pix(minCheckDelay = Duration.ofSeconds(10)))
        val quick =
            PaymentPixCharges(
                intents,
                charges,
                requests,
                sender,
                providers,
                connections,
                NoAudit,
                currentActor,
                clock,
                properties,
            )
        val now = now()

        val started = checkNotNull(transactions.execute { quick.start(request()) })

        checkRow(started.intentId).nextCheckAt shouldBe now + Duration.ofSeconds(10)
    }

    @Test
    fun `a validity outside one minute to seven days is refused with PAYMENT_INTENT_INVALID`() {
        listOf(
            Duration.ZERO,
            Duration.ofSeconds(-60),
            Duration.ofSeconds(59),
            Duration.ofDays(7).plusSeconds(1),
        ).forEach { expiresIn ->
            withClue(expiresIn) {
                val request = request(expiresIn)
                shouldThrow<InvalidInputException> { payments.startPixCharge(request) }.code shouldBe
                    PaymentsErrorCodes.PAYMENT_INTENT_INVALID
                intentsOfTarget(request.target.id) shouldBe 0
            }
        }
        listOf(Duration.ofMinutes(1), Duration.ofDays(7)).forEach { expiresIn ->
            withClue(expiresIn) {
                payments.startPixCharge(request(expiresIn)).expiresAt shouldBe now() + expiresIn
            }
        }
    }

    @Test
    fun `an intent failed before the send fails the request with REQUEST_INVALID and sends no PUT`() {
        val started = payments.startPixCharge(request())
        settle(started.intentId) { markFailed("PROVIDER_REJECTED", now()) }
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT)

        val view = payments.sendPixCharge(started.intentId)

        view.status shouldBe PaymentIntentStatus.FAILED
        view.requestStatus shouldBe PixChargeRequestStatus.FAILED
        view.copyAndPaste shouldBe null
        lastFailure(started.intentId) shouldBe "REQUEST_INVALID"
        FakePspServed.count("PUT", chargePath(started.txid)) shouldBe 0
    }

    @Test
    fun `an intent expired before the send fails the request with REQUEST_INVALID and sends no PUT`() {
        val started = payments.startPixCharge(request(Duration.ofMinutes(1)))
        clock.advance(Duration.ofMinutes(2))
        settle(started.intentId) { expire(now()) }
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT)

        val view = payments.sendPixCharge(started.intentId)

        view.status shouldBe PaymentIntentStatus.EXPIRED
        view.requestStatus shouldBe PixChargeRequestStatus.FAILED
        lastFailure(started.intentId) shouldBe "REQUEST_INVALID"
        FakePspServed.count("PUT", chargePath(started.txid)) shouldBe 0
    }

    @Test
    fun `the send refuses an active transaction`() {
        val started = payments.startPixCharge(request())

        shouldThrow<IllegalStateException> { transactions.execute { payments.sendPixCharge(started.intentId) } }

        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `the reconciliation after a timeout records the copy-and-paste found by the query`(output: CapturedOutput) {
        val logStart = output.all.length
        val started = payments.startPixCharge(request())
        val path = chargePath(started.txid)
        FakePspServed.stub("PUT", path, CREATED, chargeBody(started.txid, COPY), delayMs = PAST_READ_TIMEOUT_DELAY_MS)

        val uncertain = payments.sendPixCharge(started.intentId)

        uncertain.requestStatus shouldBe PixChargeRequestStatus.PENDING
        uncertain.copyAndPaste shouldBe null
        lastFailure(started.intentId) shouldBe "UNKNOWN_OUTCOME"
        FakePspServed.await("PUT", path) shouldBe 1
        clock.advance(Duration.ofMinutes(1))
        FakePspServed.stub("GET", path, OK, chargeBody(started.txid, COPY))

        val found = payments.sendPixCharge(started.intentId)

        found.requestStatus shouldBe PixChargeRequestStatus.SENT
        found.copyAndPaste shouldBe COPY
        FakePspServed.count("GET", path) shouldBe 1
        FakePspServed.count("PUT", path) shouldBe 1
        output.all.substring(logStart) shouldNotContain COPY
    }

    @Test
    fun `a copy-and-paste outside the pattern in the answer is UNKNOWN_OUTCOME and nothing is recorded`() {
        listOf(
            "acima de 512" to "A".repeat(MAX_COPY + 1),
            "não ASCII" to "00020126-cópia-e-cola",
            "controle" to "00020126\\u0007copia",
        ).forEach { (name, copy) ->
            withClue(name) {
                val started = payments.startPixCharge(request())
                FakePspTestServer.stubCreateCharge(started.txid, AMOUNT, chargeBody(started.txid, copy))

                val view = payments.sendPixCharge(started.intentId)

                view.requestStatus shouldBe PixChargeRequestStatus.PENDING
                view.copyAndPaste shouldBe null
                lastFailure(started.intentId) shouldBe "UNKNOWN_OUTCOME"
                pixChargeRows(started.intentId) shouldBe 0
            }
        }
    }

    @Test
    fun `a charge found by the reconciliation with a copy-and-paste outside the pattern is SENT without it`() {
        val started = payments.startPixCharge(request())
        val path = chargePath(started.txid)
        FakePspServed.stub("PUT", path, CREATED, chargeBody(started.txid, COPY), delayMs = PAST_READ_TIMEOUT_DELAY_MS)
        payments.sendPixCharge(started.intentId).requestStatus shouldBe PixChargeRequestStatus.PENDING
        FakePspServed.await("PUT", path) shouldBe 1
        clock.advance(Duration.ofMinutes(1))
        FakePspServed.stub("GET", path, OK, chargeBody(started.txid, "00020126-cópia-e-cola"))

        val found = payments.sendPixCharge(started.intentId)

        found.requestStatus shouldBe PixChargeRequestStatus.SENT
        found.copyAndPaste shouldBe null
        pixChargeRows(started.intentId) shouldBe 0
        FakePspServed.count("PUT", path) shouldBe 1
    }

    private fun request(expiresIn: Duration = Duration.ofMinutes(30)) =
        PixChargeRequest(
            PaymentIntentFixtures.PURPOSE,
            PaymentTarget("test.target", UuidV7.generate()),
            Money.of(AMOUNT),
            expiresIn,
        )

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun settle(
        id: PaymentIntentId,
        change: com.zeny.hotel.payments.domain.PaymentIntent.() -> Unit,
    ) {
        transactions.execute {
            checkNotNull(intents.intentForUpdate(id)).change()
            intents.flush()
        }
    }

    /** Uma linha da cadência de verificação. */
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

    private fun lastFailure(id: PaymentIntentId): String? =
        jdbc
            .sql(
                "SELECT last_failure FROM payments.provider_request WHERE payment_intent_id = :id " +
                    "AND operation = 'CREATE_PIX_CHARGE'",
            ).param("id", id.value)
            .query(String::class.java)
            .optional()
            .orElse(null)

    private fun pixChargeRows(id: PaymentIntentId): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.pix_charge WHERE intent_id = :id")
            .param("id", id.value)
            .query(Long::class.java)
            .single()

    private fun intentsOfTarget(target: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE target_id = :target")
            .param("target", target)
            .query(Long::class.java)
            .single()

    private fun auditEntriesContaining(text: String): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE CAST(before_state AS text) LIKE :text " +
                    "OR CAST(after_state AS text) LIKE :text",
            ).param("text", "%$text%")
            .query(Long::class.java)
            .single()

    private companion object {
        const val AMOUNT = "150.00"
        const val OK = 200
        const val CREATED = 201
        const val MAX_COPY = 512
        const val START_ACTION = "payments.pix-charge.start"
        const val COPY = "00020126580014BR.GOV.BCB.PIX0136Marcador-copia-9931"

        fun chargePath(txid: String) = PaymentRequestSendFixtures.chargePath(txid)

        /** A cobrança `ATIVA` no formato da API Pix, com o copia-e-cola [copy] (escapado já no JSON). */
        fun chargeBody(
            txid: String,
            copy: String,
        ): String = FakePspTestServer.charge(txid, "ATIVA", AMOUNT).replace("00020126-copia-e-cola", copy)
    }

    /** Fora do aspecto de `@Audited`, a descrição da trilha não tem onde ir: aqui ela é ignorada. */
    private object NoAudit : AuditContext {
        override fun track(
            entityType: String,
            entityId: Any,
            snapshot: () -> Any?,
        ) = Unit

        override fun created(
            entityType: String,
            entityId: Any,
            snapshot: () -> Any?,
        ) = Unit

        override fun record(
            entityType: String,
            entityId: Any,
            before: Any?,
            after: Any?,
        ) = Unit

        override fun attributeTo(
            userId: UserId,
            deviceSessionId: DeviceSessionId?,
        ) = Unit

        override fun approval(approvalId: UUID) = Unit

        override fun noChanges() = Unit
    }
}
