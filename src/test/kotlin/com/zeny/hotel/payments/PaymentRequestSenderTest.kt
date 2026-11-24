package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.RequestSkipReason
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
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

/**
 * O envio dos pedidos ao provedor (D4 da E14 do M7) contra o `FAKE_PSP` no WireMock, com o relógio da aplicação
 * controlado: o resultado gravado de cada resposta, o backoff até o `FAILED` na 8ª tentativa sem reenvio às cegas, o
 * provedor desligado (nada sai, nada se gasta), a transação recusada, a falha local e o log e a trilha sem credencial
 * nem texto do provedor. O banco é compartilhado: cada teste confere só os próprios pedidos e conta no WireMock só os
 * caminhos deles.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestSenderTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val clock: MutableClock,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
    @Autowired store: PaymentProviderRequestStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired refundStore: PaymentRefundStore,
    @Autowired connections: PaymentProviderConnectionSource,
    @Autowired integrated: IntegratedPaymentProviders,
    @Autowired recorder: PaymentRequestRecorder,
    @Autowired integrationLog: PaymentIntegrationLog,
    @Autowired properties: PaymentsProperties,
) : FakePspIntegrationTest() {
    private val fixtures = PaymentRequestSendFixtures(intents, refunds, requests, store, transactions, jdbc, clock)
    private val senders =
        PaymentRequestSenders(
            store,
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
    fun `a created charge turns the request SENT with the txid as the remote id, in one system trail entry`() {
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)

        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.SENT
        row.remoteRef shouldBe charge.txid
        row.inFlight shouldBe false
        row.claimToken shouldBe null
        FakePspServed.count("PUT", charge.path) shouldBe 1
        fixtures.trail(charge.id).single().userId shouldBe null
    }

    @Test
    fun `a requested refund turns the request SENT with the return id as the remote id`() {
        val refund = fixtures.refund()
        val returnId = "D12345678202611211100abcdefghijk"
        FakePspTestServer.stubRefund(
            refund.endToEndId,
            refund.reference,
            FakePspTestServer.refund(refund.reference, returnId, AMOUNT, "EM_PROCESSAMENTO"),
        )

        sender.send(refund.id) shouldBe RequestSendOutcome.Sent(returnId)

        fixtures.row(refund.id).remoteRef shouldBe returnId
        FakePspServed.count("PUT", refund.path) shouldBe 1
    }

    @Test
    fun `a 503 retries with backoff, reconciles instead of creating again and fails on the eighth with the mark`() {
        val charge = fixtures.charge()
        FakePspTestServer.stubAny(503)
        val expectedDelays = listOf(1L, 2L, 4L, 8L, 16L, 32L, 60L).map(Duration::ofMinutes)

        for ((index, delay) in expectedDelays.withIndex()) {
            val outcome = sender.send(charge.id)
            val row = fixtures.row(charge.id)
            withClue("tentativa ${index + 1}") {
                row.status shouldBe ProviderRequestStatus.PENDING
                row.attempts shouldBe index + 1
                row.nextAttemptAt shouldBe fixtures.now() + delay
                row.inFlight shouldBe true
                outcome shouldBe RequestSendOutcome.Retrying(checkNotNull(row.lastFailure), row.nextAttemptAt)
                // Antes do prazo do backoff, nada sai.
                sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED)
            }
            clock.advance(delay)
        }
        sender.send(charge.id) shouldBe RequestSendOutcome.Failed("UNKNOWN_OUTCOME")

        val failed = fixtures.row(charge.id)
        failed.status shouldBe ProviderRequestStatus.FAILED
        failed.attempts shouldBe MAX_ATTEMPTS
        failed.inFlight shouldBe true
        // Só a primeira tentativa cria; as demais, com a marca, só consultam.
        FakePspServed.count("PUT", charge.path) shouldBe 1
        FakePspServed.count("GET", charge.path) shouldBe MAX_ATTEMPTS - 1
    }

    @Test
    fun `a 400 fails on the first attempt keeping the mark, and alerts the managers`() {
        val manager = iam.createUserWith(TestGrant(INTEGRATION_MANAGE, ALL))
        val charge = fixtures.charge()
        FakePspServed.stub("PUT", charge.path, 400, """{"detail":"valor inválido"}""")

        sender.send(charge.id) shouldBe RequestSendOutcome.Failed("VALIDATION")

        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.FAILED
        row.attempts shouldBe 1
        row.lastFailure shouldBe "VALIDATION"
        row.inFlight shouldBe true
        jdbc
            .sql(
                "SELECT body FROM notifications.notification " +
                    "WHERE type = 'notifications.integration-failure' AND recipient_id = :user",
            ).param("user", manager.id.value)
            .query(String::class.java)
            .single() shouldBe "Provedor FAKE_PSP: criação da cobrança Pix — falhou (VALIDATION)"
    }

    @Test
    fun `a refused connection spends the attempt and clears the mark`() {
        val charge = fixtures.charge()
        val refusing = senders.withAdapterConnections(senders.refusingConnections())

        val outcome = refusing.send(charge.id)

        val row = fixtures.row(charge.id)
        outcome shouldBe RequestSendOutcome.Retrying("UNAVAILABLE", row.nextAttemptAt)
        row.status shouldBe ProviderRequestStatus.PENDING
        row.attempts shouldBe 1
        row.inFlight shouldBe false
        row.claimedEnvironment shouldBe null
        row.claimToken shouldBe null
    }

    @Test
    fun `a disabled provider sends nothing and spends nothing, and the next run after enabling it sends`() {
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
        jdbc.resetFakePspSettings()

        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_CONFIGURED)
        sender.sendDue()

        FakePspServed.total() shouldBe 0
        val untouched = fixtures.row(charge.id)
        untouched.attempts shouldBe 0
        untouched.inFlight shouldBe false
        untouched.claimToken shouldBe null
        untouched.version shouldBe 0

        iam.enableFakePsp()
        sender.sendDue()

        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }

    @Test
    fun `send and sendDue refuse to run inside a transaction`() {
        val charge = fixtures.charge()

        transactions.executeWithoutResult {
            shouldThrow<IllegalStateException> { sender.send(charge.id) }
            shouldThrow<IllegalStateException> { sender.sendDue() }
        }

        FakePspServed.total() shouldBe 0
        fixtures.row(charge.id).version shouldBe 0
    }

    @Test
    fun `a request that cannot go out fails locally with REQUEST_INVALID, without a call, a mark or an attempt`() {
        val expired = fixtures.charge(validity = Duration.ofMinutes(1))
        clock.advance(Duration.ofMinutes(2))
        val withoutValidity = fixtures.chargeWithoutValidity()
        val withoutEndToEndId = fixtures.refundWithoutEndToEndId()

        for (id in listOf(expired.id, withoutValidity.id, withoutEndToEndId)) {
            withClue(id) {
                sender.send(id) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
                val row = fixtures.row(id)
                row.status shouldBe ProviderRequestStatus.FAILED
                row.lastFailure shouldBe "REQUEST_INVALID"
                row.attempts shouldBe 0
                row.inFlight shouldBe false
            }
        }
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `log and trail carry neither the credential, the body nor the provider text`(output: CapturedOutput) {
        val start = output.all.length
        val charge = fixtures.charge()
        FakePspServed.stub(
            "PUT",
            charge.path,
            403,
            """{"detail":"Pagador Maria Souza sem acesso, ${FakePspTestServer.bearer}","pixCopiaECola":"00020126"}""",
        )

        sender.send(charge.id) shouldBe RequestSendOutcome.Failed("FORBIDDEN")

        val logs = output.all.substring(start)
        logs shouldContain charge.id.toString()
        logs shouldContain "FORBIDDEN"
        val trail = fixtures.trail(charge.id)
        trail shouldHaveSize 1
        val texts = listOf(logs, trail.single().before.orEmpty(), trail.single().after.orEmpty())
        for (text in texts) {
            text shouldNotContain FakePspTestServer.CLIENT_ID
            text shouldNotContain FakePspTestServer.CLIENT_SECRET
            text shouldNotContain FakePspTestServer.bearer.removePrefix("Bearer ")
            text shouldNotContain "Maria"
            text shouldNotContain "00020126"
            text shouldNotContain "Pagador"
        }
        trail.single().after.orEmpty() shouldNotContain charge.txid
    }

    @Test
    fun `an unknown or no longer pending request is skipped without a call`() {
        sender.send(UuidV7.generate()) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_PENDING)
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
        sender.send(charge.id)

        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_PENDING)
        FakePspServed.count("PUT", charge.path) shouldBe 1
        fixtures.trail(charge.id) shouldHaveSize 1
    }

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val MAX_ATTEMPTS = 8
        val INTEGRATION_MANAGE =
            PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE }
    }
}
