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
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.PixChargeRequestHandler
import com.zeny.hotel.payments.application.ProviderRequestHandler
import com.zeny.hotel.payments.application.ProviderRequestHandlers
import com.zeny.hotel.payments.application.ProviderWriteResult
import com.zeny.hotel.payments.application.Reconciliation
import com.zeny.hotel.payments.application.RefundRequestHandler
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.RequestSkipReason
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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

/**
 * Lacunas do envio dos pedidos ao provedor (E14 do M7) atacadas pelo testador: falhas que não vêm da porta, a porta
 * desligada no meio de uma escrita, a capacidade ausente, as respostas 401 e 404 numa escrita, a renovação da tomada
 * perdida antes do reenvio, a devolução da trilha sem retrato novo, a conciliação abandonada retomada, o valor da
 * devolução enviada e a disputa determinística entre duas execuções com a escrita no ar.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList", "LargeClass") // os beans do envio e do apoio
class PaymentRequestSendGapsTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val clock: MutableClock,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val refundStore: PaymentRefundStore,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val integrated: IntegratedPaymentProviders,
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val handlers: ProviderRequestHandlers,
    @Autowired integrationLog: PaymentIntegrationLog,
    @Autowired private val properties: PaymentsProperties,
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
    fun `a provider switched off before the write releases the claim and clears the mark without an attempt`() {
        val charge = fixtures.charge()
        val unconfigured = senders.withAdapterConnections(PaymentRequestSenders.NO_CONNECTION)

        unconfigured.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_CONFIGURED)

        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.PENDING
        row.attempts shouldBe 0
        row.lastFailure shouldBe null
        row.inFlight shouldBe false
        row.claimedEnvironment shouldBe null
        row.claimToken shouldBe null
        row.claimedUntil shouldBe null
        FakePspServed.total() shouldBe 0

        // Religado, o mesmo pedido sai na próxima execução, sem consulta (nada saiu antes).
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)
        FakePspServed.count("GET", charge.path) shouldBe 0
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }

    @Test
    fun `an exception outside the port after the claim counts as a temporary INTERNAL_ERROR and keeps the mark`() {
        val charge = fixtures.charge()
        val broken = senderWith(handlers = ProviderRequestHandlers(listOf(ThrowingChargeHandler())))

        val outcome = broken.send(charge.id)

        val row = fixtures.row(charge.id)
        outcome shouldBe RequestSendOutcome.Retrying("INTERNAL_ERROR", row.nextAttemptAt)
        row.status shouldBe ProviderRequestStatus.PENDING
        row.attempts shouldBe 1
        row.lastFailure shouldBe "INTERNAL_ERROR"
        row.inFlight shouldBe true
        row.claimToken shouldBe null
        row.nextAttemptAt shouldBe fixtures.now() + Duration.ofMinutes(1)
        // Com a marca, a próxima execução consulta antes de criar.
        clock.advance(Duration.ofMinutes(1))
        FakePspServed.stub("GET", charge.path, OK, FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)
        FakePspServed.count("PUT", charge.path) shouldBe 0
    }

    @Test
    fun `a provider without the charge capability fails locally with CAPABILITY_MISSING, no call, mark or attempt`() {
        val charge = fixtures.charge()
        val providers = PaymentProviders(emptyList(), emptyList())
        val withoutCapability =
            senderWith(
                handlers =
                    ProviderRequestHandlers(
                        listOf(
                            PixChargeRequestHandler(intents, providers, clock),
                            RefundRequestHandler(intents, refundStore, providers),
                        ),
                    ),
            )

        withoutCapability.send(charge.id) shouldBe RequestSendOutcome.Failed("CAPABILITY_MISSING")

        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.FAILED
        row.lastFailure shouldBe "CAPABILITY_MISSING"
        row.attempts shouldBe 0
        row.inFlight shouldBe false
        row.claimToken shouldBe null
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `a 401 or a 404 on the write fails permanently on the first attempt and keeps the mark`() {
        val unauthorized = fixtures.charge()
        val notFound = fixtures.charge()
        FakePspServed.stub("PUT", unauthorized.path, UNAUTHORIZED, """{"detail":"token inválido"}""")
        FakePspServed.stub("PUT", notFound.path, NOT_FOUND, """{"detail":"recurso inexistente"}""")

        for ((charge, code) in listOf(unauthorized to "UNAUTHORIZED", notFound to "NOT_FOUND")) {
            withClue(code) {
                sender.send(charge.id) shouldBe RequestSendOutcome.Failed(code)
                val row = fixtures.row(charge.id)
                row.status shouldBe ProviderRequestStatus.FAILED
                row.attempts shouldBe 1
                row.lastFailure shouldBe code
                row.inFlight shouldBe true
                row.claimToken shouldBe null
            }
        }
    }

    @Test
    fun `a lost renewal after the query proved nothing exists sends no PUT`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", charge.path, NOT_FOUND)
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
        val losingRenewal =
            object : PaymentProviderRequestStore by store {
                override fun renewForResend(
                    id: UUID,
                    token: UUID,
                    until: Instant,
                    environment: PaymentProviderEnvironment,
                ): UUID? = null
            }

        senderWith(store = losingRenewal).send(charge.id) shouldBe
            RequestSendOutcome.Skipped(RequestSkipReason.NOT_RECORDED)

        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 0
        val row = fixtures.row(charge.id)
        row.status shouldBe ProviderRequestStatus.PENDING
        row.inFlight shouldBe true
        row.remoteRef shouldBe null
    }

    @Test
    fun `NOT_CONFIGURED on the query releases the claim without a trail entry`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        val unconfigured = senders.withAdapterConnections(PaymentRequestSenders.NO_CONNECTION)

        unconfigured.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.NOT_CONFIGURED)

        fixtures.row(charge.id).claimToken shouldBe null
        fixtures.trail(charge.id).shouldBeEmpty()
    }

    @Test
    fun `the refund sent to the provider carries the refund amount, not the paid amount`() {
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val intent = paidIntent("150.00", endToEndId)
        val refund = refunds.request(intent.id, Money.of("40.00"))
        val id = requests.enqueueRefund(refund.id).id
        val path = "${FakePspTestServer.BASE_PATH}/pix/$endToEndId/devolucao/${refund.reference}"
        val returnId = "D12345678202611211100partialrfnd"
        FakePspTestServer.stubRefund(
            endToEndId,
            refund.reference,
            FakePspTestServer.refund(refund.reference, returnId, "40.00", "EM_PROCESSAMENTO"),
        )

        sender.send(id) shouldBe RequestSendOutcome.Sent(returnId)

        val body =
            FakePspTestServer.server
                .findAll(putRequestedFor(urlEqualTo(path)))
                .single()
                .bodyAsString
        body shouldContain "\"valor\":\"40.00\""
    }

    /**
     * Decisão D3 da E02: no caminho de escrita, um pedido `REFUND` cuja devolução não está mais `REQUESTED` falha com
     * o código local `REQUEST_INVALID`, sem nenhuma chamada ao provedor e sem a marca de escrita em curso.
     */
    @Test
    fun `a refund failed locally with its request pending fails REQUEST_INVALID and sends no PUT`() {
        val found = fixtures.refund()
        val refundId = checkNotNull(fixtures.row(found.id).refundId)
        refunds.fail(refundId, "REFUSED", fixtures.now())
        FakePspTestServer.stubRefund(
            found.endToEndId,
            found.reference,
            FakePspTestServer.refund(found.reference, "D12345678202611211100failedlocal", AMOUNT, "EM_PROCESSAMENTO"),
        )

        sender.send(found.id) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")

        FakePspServed.count("PUT", found.path) shouldBe 0
        val row = fixtures.row(found.id)
        row.status shouldBe ProviderRequestStatus.FAILED
        row.lastFailure shouldBe "REQUEST_INVALID"
        row.inFlight shouldBe false
    }

    @Test
    fun `a second send while the write is in the air is skipped as CLAIMED, deterministically, and one PUT goes out`() {
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)
        val inner = mutableListOf<RequestSendOutcome>()
        val first =
            senders.withAdapterConnections(
                senders.observedConnections {
                    // Logo antes do HTTP da primeira escrita: a tomada já está gravada.
                    if (inner.isEmpty()) inner += sender.send(charge.id)
                },
            )

        first.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        inner shouldBe listOf(RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED))
        FakePspServed.count("PUT", charge.path) shouldBe 1
        FakePspServed.count("GET", charge.path) shouldBe 0
        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
    }

    @Test
    fun `an abandoned reconciliation is resumed after its deadline, without a second creation`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        checkNotNull(store.tryClaimReconciliation(charge.id, fixtures.now(), fixtures.now() + Duration.ofMinutes(1)))

        // A conciliação tomada e abandonada ainda tem prazo: ninguém consulta nem cria.
        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED)
        FakePspServed.total() shouldBe 0

        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", charge.path, OK, FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 0
        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
    }

    @Test
    fun `a resend abandoned after the renewal is reconciled after its deadline, without a second PUT`() {
        val charge = fixtures.charge()
        fixtures.claimWithoutResult(charge.id)
        clock.advance(Duration.ofMinutes(2))
        val token =
            checkNotNull(
                store.tryClaimReconciliation(charge.id, fixtures.now(), fixtures.now() + Duration.ofMinutes(1)),
            )
        checkNotNull(
            store.renewForResend(
                charge.id,
                token,
                fixtures.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.HOMOLOGATION,
            ),
        )

        sender.send(charge.id) shouldBe RequestSendOutcome.Skipped(RequestSkipReason.CLAIMED)
        FakePspServed.total() shouldBe 0

        clock.advance(Duration.ofMinutes(2))
        FakePspServed.stub("GET", charge.path, OK, FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT))
        sender.send(charge.id) shouldBe RequestSendOutcome.Sent(charge.txid)

        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 0
    }

    private fun senderWith(
        store: PaymentProviderRequestStore = this.store,
        handlers: ProviderRequestHandlers = this.handlers,
    ) = PaymentRequestSender(store, connections, integrated, recorder, handlers, clock, properties)

    private fun paidIntent(
        amount: String,
        endToEndId: String,
    ): PaymentIntent =
        checkNotNull(
            transactions.execute {
                val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
                val intent =
                    PaymentIntent.start(
                        PaymentIntentFixtures.PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of(amount),
                        PaymentRequestSendFixtures.FAKE_PSP,
                        null,
                        now,
                        now + Duration.ofDays(1),
                    )
                val reference = PaymentIdentifiers.newServerReference()
                intent.markPending(reference)
                intent.markSucceeded(reference, now, endToEndId)
                intents.add(intent)
                intents.flush()
                intent
            },
        )

    /** Um envio de cobrança que falha fora da porta, depois da tomada. */
    private class ThrowingChargeHandler : ProviderRequestHandler {
        override val operation = ProviderRequestOperation.CREATE_PIX_CHARGE

        override fun send(request: PaymentProviderRequest): ProviderWriteResult = error("falha inesperada")

        override fun reconcile(request: PaymentProviderRequest): Reconciliation = error("não consultado")
    }

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val OK = 200
        const val UNAUTHORIZED = 401
        const val NOT_FOUND = 404
    }
}
