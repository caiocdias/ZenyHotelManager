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
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * A conciliação antes de qualquer repetição (D4 e Review Focus 2 da E14 do M7), contra o `FAKE_PSP` no WireMock: a
 * escrita incerta (resposta depois do prazo de leitura) e a queda entre a chamada e a gravação deixam a marca; a
 * próxima execução consulta, e só grava `SENT` com o recurso achado, só reenvia (com o mesmo `txid`) quando a consulta
 * prova que ele não existe, e falha fechado (marca mantida, nada criado) no resto. Sem configuração na consulta, nada
 * se gasta; com o ambiente trocado, nada é consultado; depois da 8ª, o `retry` concilia antes de criar.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestReconciliationTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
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
    fun `a write answered after the read timeout keeps the mark, and the next run finds the charge without creating`() {
        val charge = fixtures.charge()
        FakePspServed.stub("PUT", charge.path, CREATED, chargeBody(charge), delayMs = PAST_READ_TIMEOUT_DELAY_MS)

        sender.send(charge.id) shouldBe RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + ONE_MINUTE)
        val uncertain = fixtures.row(charge.id)
        uncertain.inFlight shouldBe true
        uncertain.attempts shouldBe 1
        FakePspServed.await("PUT", charge.path) shouldBe 1

        clock.advance(ONE_MINUTE)
        FakePspServed.stub("GET", charge.path, OK, chargeBody(charge))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        val sent = fixtures.row(charge.id)
        sent.status shouldBe ProviderRequestStatus.SENT
        sent.remoteRef shouldBe charge.txid
        sent.inFlight shouldBe false
        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }

    @Test
    fun `a crash between the call and the result is reconciled after the claim expires, never sent again blind`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        FakePspServed.stub("GET", charge.path, OK, chargeBody(charge))

        // O prazo da tomada ainda vale: ninguém consulta nem cria.
        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED)
        FakePspServed.total() shouldBe 0

        clock.advance(Duration.ofMinutes(2))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 0
    }

    @Test
    fun `a 404 on the query proves nothing exists, and the charge is sent again with the same txid`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", charge.path, NOT_FOUND)
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)

        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 1
        fixtures.row(charge.id).remoteRef shouldBe charge.txid
    }

    @Test
    fun `a refund marked without result is reconciled by its status, and a 404 sends it again with the same id`() {
        val found = fixtures.refund()
        val returnId = "D12345678202611211100abcdefghijk"
        val body = FakePspTestServer.refund(found.reference, returnId, AMOUNT, "DEVOLVIDO")
        fixtures.claimWithoutResult(found.id)
        val missing = fixtures.refund()
        fixtures.claimWithoutResult(missing.id)
        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", found.path, OK, body)
        FakePspServed.stub("GET", missing.path, NOT_FOUND)
        FakePspTestServer.stubRefund(
            missing.endToEndId,
            missing.reference,
            FakePspTestServer.refund(missing.reference, returnId, AMOUNT, "EM_PROCESSAMENTO"),
        )

        sender.send(found.id) shouldBe RequestSendOutcome.Sent(returnId)
        sender.send(missing.id) shouldBe RequestSendOutcome.Sent(returnId)

        FakePspServed.count("PUT", found.path) shouldBe 0
        FakePspServed.count("GET", missing.path) shouldBe 1
        FakePspServed.count("PUT", missing.path) shouldBe 1
    }

    @Test
    fun `a 503 or a charge that does not match on the query creates nothing and keeps the mark`() {
        val unavailable = fixtures.charge()
        val mismatched = fixtures.charge()
        fixtures.claimWithoutResult(unavailable.id)
        fixtures.claimWithoutResult(mismatched.id)
        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", unavailable.path, UNAVAILABLE)
        FakePspServed.stub(
            "GET",
            mismatched.path,
            OK,
            FakePspTestServer.charge(mismatched.txid, "ATIVA", "149.99"),
        )

        for (charge in listOf(unavailable, mismatched)) {
            withClue(charge.txid) {
                sender.send(charge.id) shouldBe
                    RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + ONE_MINUTE)
                val row = fixtures.row(charge.id)
                row.status shouldBe ProviderRequestStatus.PENDING
                row.inFlight shouldBe true
                row.attempts shouldBe 1
                row.lastFailure shouldBe "UNKNOWN_OUTCOME"
                FakePspServed.count("GET", charge.path) shouldBe 1
                FakePspServed.count("PUT", charge.path) shouldBe 0
            }
        }
    }

    @Test
    fun `NOT_CONFIGURED on the query spends no attempt and keeps the mark`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        val unconfigured = senders.withAdapterConnections(PaymentRequestSenders.NO_CONNECTION)

        unconfigured.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_CONFIGURED)

        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.PENDING
        row.attempts shouldBe 0
        row.lastFailure shouldBe null
        row.inFlight shouldBe true
        row.claimToken shouldBe null
        row.claimedUntil shouldBe null
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `an environment switched between the write and the query is ambiguous without querying`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        jdbc.sql("UPDATE payments.provider_settings SET environment = 'PRODUCTION' WHERE code = 'FAKE_PSP'").update()

        sender.send(charge.id) shouldBe RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + ONE_MINUTE)

        val row = fixtures.row(charge.id)
        row.inFlight shouldBe true
        row.claimedEnvironment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `after the eighth failure the retry reconciles before creating`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        FakePspServed.stub("GET", charge.path, UNAVAILABLE)
        repeat(MAX_ATTEMPTS) {
            clock.advance(Duration.ofHours(2))
            sender.send(charge.id)
        }
        val failed = fixtures.row(charge.id)
        failed.status shouldBe ProviderRequestStatus.FAILED
        failed.inFlight shouldBe true
        FakePspServed.count("GET", charge.path) shouldBe MAX_ATTEMPTS

        actingAs(manager()) { requests.retry(charge.id) }
        FakePspServed.stub("GET", charge.path, OK, chargeBody(charge))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        FakePspServed.count("GET", charge.path) shouldBe MAX_ATTEMPTS + 1
        FakePspServed.count("PUT", charge.path) shouldBe 0
    }

    @Test
    fun `a marked request whose intent expired is queried before any local failure, and keeps the mark unproven`() {
        val charge = fixtures.charge(validity = Duration.ofMinutes(5))
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(10))
        FakePspServed.stub("GET", charge.path, UNAVAILABLE)

        sender.send(charge.id) shouldBe RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + ONE_MINUTE)

        val unproven = fixtures.row(charge.id)
        unproven.status shouldBe ProviderRequestStatus.PENDING
        unproven.inFlight shouldBe true
        FakePspServed.count("GET", charge.path) shouldBe 1

        // Com a prova de que nada existe, a falha local vale e a marca some.
        clock.advance(ONE_MINUTE)
        FakePspServed.stub("GET", charge.path, NOT_FOUND)
        sender.send(charge.id) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")

        val failed = fixtures.row(charge.id)
        failed.status shouldBe ProviderRequestStatus.FAILED
        failed.lastFailure shouldBe "REQUEST_INVALID"
        failed.inFlight shouldBe false
        FakePspServed.count("GET", charge.path) shouldBe 2
        FakePspServed.count("PUT", charge.path) shouldBe 0
    }

    private fun chargeBody(charge: PaymentRequestSendFixtures.Charge) =
        FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT)

    private fun manager(): UserId =
        iam
            .createUserWith(
                TestGrant(
                    PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE },
                    ALL,
                ),
            ).id

    private fun <T> actingAs(
        user: UserId,
        block: () -> T,
    ): T {
        val jwt =
            Jwt
                .withTokenValue("token")
                .header("alg", "none")
                .subject(user.toString())
                .claim("sid", UuidV7.generate().toString())
                .build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
        try {
            return block()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val OK = 200
        const val CREATED = 201
        const val NOT_FOUND = 404
        const val UNAVAILABLE = 503
        const val MAX_ATTEMPTS = 8
        val ONE_MINUTE: Duration = Duration.ofMinutes(1)
    }
}
