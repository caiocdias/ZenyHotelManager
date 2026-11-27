package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDER_ID
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.TERMINAL
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.ProviderRequestHandlers
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalOperationRequestHandler
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.application.TerminalOperations
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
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
import java.util.UUID

/**
 * O envio da operação de terminal (D4 da E18 do M7) contra o `FAKE_PSP` no WireMock: a order sai com o id do terminal
 * gravado na criação da intenção (mesmo com a configuração repontada) e a referência do pedido, e o pedido fica `SENT`
 * com o id da order, de qualquer tamanho do formato; a intenção que já não está `PENDING`, ou vencida, não chama nada
 * (`REQUEST_INVALID`); o provedor da intenção recebe o envio mesmo depois de trocar `card-provider`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do envio e do apoio
class TerminalOperationSendTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val operations: TerminalOperationStore,
    @Autowired private val requests: PaymentRequests,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val integrated: IntegratedPaymentProviders,
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val integrationLog: PaymentIntegrationLog,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val audit: AuditContext,
    @Autowired private val currentActor: CurrentActor,
    @Autowired private val terminalOperations: TerminalOperations,
) : FakePspIntegrationTest() {
    private val support = TerminalOperationTestSupport(payments, jdbc)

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
    fun `the send takes the order to the PSP with the recorded terminal and leaves the request SENT`() {
        val started = support.start(amount = "75.50")
        val reference = support.reference(started.intentId)
        TerminalOperationTestSupport.stubCreate(
            reference,
            TerminalOperationTestSupport.order(reference, amount = "75.50"),
        )

        val view = payments.sendTerminalOperation(started.intentId)

        view shouldBe
            TerminalOperationView(
                started.intentId,
                TerminalOperationTestSupport.ALIAS,
                TerminalOperationRequestStatus.SENT,
                held = false,
            )
        val request = requestStore.find(support.requestId(started.intentId))
        request?.status shouldBe ProviderRequestStatus.SENT
        request?.remoteRef shouldBe ORDER_ID
        request?.inFlight shouldBe false
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(ORDERS))
                .withHeader("X-Idempotency-Key", equalTo(reference))
                .withRequestBody(matchingJsonPath("$.external_reference", equalTo(reference)))
                .withRequestBody(matchingJsonPath("$.config.point.terminal_id", equalTo(TERMINAL)))
                .withRequestBody(matchingJsonPath("$.transactions.payments[0].amount", equalTo("75.50"))),
        )
        // O registro de integração guarda o id da order como referência remota (sem texto do provedor).
        remoteRefsOf(support.requestId(started.intentId)) shouldBe listOf(ORDER_ID)
        // O intent segue PENDING: quem confirma é a verificação pela consulta (Task 3), nunca o envio.
        payments.intent(started.intentId)?.status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `the terminal id sent is the one recorded at the start even if the configuration points elsewhere`() {
        val started = support.start()
        val reference = support.reference(started.intentId)
        TerminalOperationTestSupport.stubCreate(reference, TerminalOperationTestSupport.order(reference))
        val repointed =
            properties.copy(
                smartPos =
                    properties.smartPos.copy(
                        terminals = mapOf(TerminalOperationTestSupport.ALIAS to "OTHER_ID"),
                    ),
            )
        val service =
            TerminalOperations(
                intents,
                operations,
                requests,
                sender,
                PaymentProviders(emptyList(), emptyList()),
                connections,
                repointed,
                audit,
                currentActor,
                clock,
            )

        service.send(started.intentId).requestStatus shouldBe TerminalOperationRequestStatus.SENT

        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(ORDERS))
                .withRequestBody(matchingJsonPath("$.config.point.terminal_id", equalTo(TERMINAL))),
        )
    }

    @Test
    fun `an order id of twenty nine characters with thirteen digits is recorded as the remote reference`() {
        val started = support.start()
        val reference = support.reference(started.intentId)
        val longId = "ORD1234567890123ABCDEFGHIJKLM"
        longId.length shouldBe 29
        TerminalOperationTestSupport.stubCreate(reference, TerminalOperationTestSupport.order(reference, id = longId))

        payments.sendTerminalOperation(started.intentId).requestStatus shouldBe TerminalOperationRequestStatus.SENT

        requestStore.find(support.requestId(started.intentId))?.remoteRef shouldBe longId
    }

    @Test
    fun `an intent that is no longer pending or is expired has its request failed without any call`() {
        val failed = support.start()
        val expired = support.start(expiresIn = Duration.ofMinutes(1))
        val failedReference = support.reference(failed.intentId)
        val expiredReference = support.reference(expired.intentId)
        listOf(failedReference, expiredReference).forEach {
            TerminalOperationTestSupport.stubCreate(it, TerminalOperationTestSupport.order(it))
        }
        transactions.execute {
            checkNotNull(intents.intentForUpdate(failed.intentId)).markFailed("SMART_POS_DECLINED", clock.instant())
            intents.flush()
        }
        clock.advance(Duration.ofMinutes(2))

        payments.sendTerminalOperation(failed.intentId).requestStatus shouldBe TerminalOperationRequestStatus.FAILED
        payments.sendTerminalOperation(expired.intentId).requestStatus shouldBe TerminalOperationRequestStatus.FAILED

        listOf(failed, expired).forEach {
            requestStore.find(support.requestId(it.intentId))?.lastFailure shouldBe "REQUEST_INVALID"
        }
        support.creations(failedReference) shouldBe 0
        support.creations(expiredReference) shouldBe 0
    }

    @Test
    fun `the provider of the intent receives the send after the card provider selection is changed`() {
        val started = support.start()
        val reference = support.reference(started.intentId)
        TerminalOperationTestSupport.stubCreate(reference, TerminalOperationTestSupport.order(reference))
        // A seleção agora não tem provedor de cartão: o pedido segue pelo provedor que a intenção gravou.
        val unselected = PaymentProviders(emptyList(), listOf(FakePspPaymentProvider(connections, integrationLog)))
        unselected.card().shouldBeNull()
        val handlers =
            ProviderRequestHandlers(listOf(TerminalOperationRequestHandler(intents, operations, unselected, clock)))
        val resender =
            PaymentRequestSender(requestStore, connections, integrated, recorder, handlers, clock, properties)

        resender.send(support.requestId(started.intentId)) shouldBe RequestSendOutcome.Sent(ORDER_ID)

        support.creations(reference) shouldBe 1
    }

    @Test
    fun `starting the terminal operation outside a transaction is refused and records nothing`() {
        val request =
            CardIntentRequest(
                PaymentPurpose("test.payment"),
                PaymentTarget("test.target", UuidV7.generate()),
                Money.of(TerminalOperationTestSupport.AMOUNT),
                CardMode.SMART_POS,
                null,
                TerminalOperationTestSupport.ALIAS,
            )

        val refused = shouldThrow<IllegalStateException> { terminalOperations.start(request, Duration.ofMinutes(5)) }

        // Recusado pela própria operação, antes de qualquer gravação (não por um efeito colateral sem transação).
        refused.message.orEmpty() shouldContain "transação"

        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE target_id = :target")
            .param("target", request.target.id)
            .query(Long::class.java)
            .single() shouldBe 0L
    }

    /** As referências remotas gravadas no registro de integração para as chamadas do pedido [requestId]. */
    private fun remoteRefsOf(requestId: UUID): List<String?> =
        jdbc
            .sql(
                "SELECT remote_ref FROM payments.integration_call WHERE operation = 'startOperation' " +
                    "AND correlation_ref = :request ORDER BY id",
            ).param("request", requestId.toString())
            .query { rs, _ -> rs.getString("remote_ref") }
            .list()
}
