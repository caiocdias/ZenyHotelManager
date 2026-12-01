package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDERS
import com.zeny.hotel.payments.TerminalOperationTestSupport.Companion.ORDER_ID
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.temporal.ChronoUnit

/**
 * O envio da pré-autorização Smart POS pelos pedidos (D6, D8 e D11 e Review Focus 4 da E23 do M7), contra o `FAKE_PSP`
 * no WireMock: a order sai `MANUAL`, com a referência do pedido como `external_reference` e chave idempotente, e o
 * repetido não cria outra; depois de um timeout, a busca pela referência decide (a order que casa é `SENT`, nenhuma
 * reenvia com a mesma chave só com a pré-autorização `PENDING` na janela, e a que não casa segura a pré-autorização);
 * a leitura do terminal; e o reporte, a liberação e a captura do TEF recusam a pré-autorização Smart POS antes do
 * TEF desligado.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [
            CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT,
            "zeny.payments.tef.enabled=false",
        ],
)
@Suppress("LongParameterList") // os beans do envio e do apoio
class TerminalAuthorizationRequestTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val checks: TerminalAuthorizationChecks,
) : FakePspIntegrationTest() {
    private val support = TerminalAuthorizationTestSupport(payments, jdbc)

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
    fun `the send creates a MANUAL order with the request reference and the repeat creates no second one`() {
        val id = support.start(amount = "75.50")
        val reference = support.reference(id)
        TerminalOperationTestSupport.stubCreate(reference, order(reference, amount = "75.50"))

        val view = payments.sendCardAuthorization(id)

        view shouldBe
            CardAuthorizationTerminalView(
                id,
                TerminalOperationTestSupport.ALIAS,
                TerminalOperationRequestStatus.SENT,
                held = false,
            )
        val request = requestStore.find(support.requestId(id)).shouldNotBeNull()
        request.status shouldBe ProviderRequestStatus.SENT
        request.remoteRef shouldBe ORDER_ID
        request.inFlight shouldBe false
        FakePspTestServer.server.verify(
            1,
            postRequestedFor(urlEqualTo(ORDERS))
                .withHeader("X-Idempotency-Key", equalTo(reference))
                .withRequestBody(matchingJsonPath("$.external_reference", equalTo(reference)))
                .withRequestBody(matchingJsonPath("$.capture_mode", equalTo("manual")))
                .withRequestBody(matchingJsonPath("$.transactions.payments[0].amount", equalTo("75.50")))
                .withRequestBody(
                    matchingJsonPath("$.config.point.terminal_id", equalTo(TerminalOperationTestSupport.TERMINAL)),
                ),
        )

        payments.sendCardAuthorization(id) shouldBe view
        support.creations(reference) shouldBe 1
        // A pré-autorização segue pendente: quem a confirma é a verificação (Task 3).
        support.statusOf(id) shouldBe "PENDING"
    }

    @Test
    fun `after a read timeout one order that matches is recorded SENT without a second creation`() {
        val id = support.start()
        val reference = support.reference(id)
        uncertainSend(id, reference)

        clock.advance(ONE_MINUTE)
        TerminalOperationTestSupport.stubSearch(reference, order(reference))

        sender.send(support.requestId(id)) shouldBe RequestSendOutcome.Sent(ORDER_ID)

        val request = requestStore.find(support.requestId(id))
        request?.status shouldBe ProviderRequestStatus.SENT
        request?.remoteRef shouldBe ORDER_ID
        request?.inFlight shouldBe false
        support.creations(reference) shouldBe 1
        payments.cardAuthorizationTerminal(id)?.held shouldBe false
    }

    @Test
    fun `after a read timeout zero orders resend with the same key while the authorization is PENDING in the window`() {
        val id = support.start()
        val reference = support.reference(id)
        uncertainSend(id, reference)

        clock.advance(ONE_MINUTE)
        TerminalOperationTestSupport.stubSearch(reference)
        TerminalOperationTestSupport.stubCreate(reference, order(reference))

        sender.send(support.requestId(id)) shouldBe RequestSendOutcome.Sent(ORDER_ID)

        FakePspTestServer.server.verify(
            2,
            postRequestedFor(urlEqualTo(ORDERS)).withHeader("X-Idempotency-Key", equalTo(reference)),
        )
    }

    @Test
    fun `after a read timeout zero orders outside the window resend nothing and keep the mark`() {
        val id = support.start(expiresIn = Duration.ofMinutes(2))
        val reference = support.reference(id)
        uncertainSend(id, reference)

        clock.advance(Duration.ofMinutes(3))
        TerminalOperationTestSupport.stubSearch(reference)
        TerminalOperationTestSupport.stubCreate(reference, order(reference))

        sender.send(support.requestId(id)).javaClass shouldBe RequestSendOutcome.Retrying::class.java

        val request = requestStore.find(support.requestId(id))
        request?.status shouldBe ProviderRequestStatus.PENDING
        request?.inFlight shouldBe true
        support.creations(reference) shouldBe 1
        payments.cardAuthorizationTerminal(id)?.held shouldBe false
    }

    @Test
    fun `an order of another terminal, amount or capture mode, or two orders are ambiguous and the check holds them`() {
        val mismatches =
            mapOf<String, (String) -> List<String>>(
                "another terminal" to { reference -> listOf(order(reference, terminal = "OTHER_TERMINAL")) },
                "another amount" to { reference -> listOf(order(reference, amount = "51.00")) },
                "a sale order" to { reference -> listOf(order(reference, capture = null)) },
                "another reference" to { _ -> listOf(order("z".repeat(REFERENCE_LENGTH))) },
                "two orders" to { reference -> listOf(order(reference), order(reference, id = "ORD02")) },
            )
        mismatches.forEach { (name, orders) ->
            withClue(name) {
                val id = support.start(expiresIn = Duration.ofMinutes(1))
                val reference = support.reference(id)
                uncertainSend(id, reference)
                clock.advance(ONE_MINUTE)
                TerminalOperationTestSupport.stubSearch(reference, *orders(reference).toTypedArray())

                sender.send(support.requestId(id)) shouldBe
                    RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", now() + Duration.ofMinutes(2))

                // O pedido não segura nada: a pré-autorização só fica segura pela verificação.
                val request = requestStore.find(support.requestId(id))
                request?.status shouldBe ProviderRequestStatus.PENDING
                request?.inFlight shouldBe true
                support.creations(reference) shouldBe 1
                payments.cardAuthorizationTerminal(id)?.held shouldBe false

                clock.advance(Duration.ofMinutes(4))
                checks.check(id) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)
                payments.cardAuthorizationTerminal(id)?.held shouldBe true
                jdbc
                    .sql("SELECT held_reason FROM payments.terminal_authorization WHERE authorization_id = :id")
                    .param("id", id.value)
                    .query(String::class.java)
                    .single() shouldBe "MISMATCH"
                support.statusOf(id) shouldBe "PENDING"
            }
        }
    }

    @Test
    fun `the terminal view is null for a TEF authorization and for an unknown one`() {
        val tef = CardAuthorizationId.new()
        jdbc
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, created_at, updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'PENDING',
                    now() + interval '15 minutes', now(), now(), 0)
                """.trimIndent(),
            ).param("id", tef.value)
            .update()

        payments.cardAuthorizationTerminal(tef).shouldBeNull()
        payments.cardAuthorizationTerminal(CardAuthorizationId.new()).shouldBeNull()
    }

    @Test
    fun `the TEF report and release refuse a Smart POS authorization and the capture of a pending one is not active`() {
        val id = support.start()
        val report = CardPaymentsTestSupport(payments, jdbc).approved()
        val before = support.requests(id)

        shouldThrow<BusinessRuleException> { payments.reportCardAuthorizationResult(id, report) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED
        shouldThrow<BusinessRuleException> { payments.reportCardAuthorizationRelease(id, report) }.code shouldBe
            PaymentsErrorCodes.CARD_AUTHORIZATION_MODE_NOT_SUPPORTED
        // Desde a E26, a captura Smart POS existe: com o TEF desligado nesta classe, a pendente não está ativa.
        shouldThrow<ConflictException> {
            payments.startCardCapture(id, Money.of("10.00"), PaymentPurpose("test.capture"))
        }.code shouldBe PaymentsErrorCodes.CARD_AUTHORIZATION_NOT_ACTIVE

        support.statusOf(id) shouldBe "PENDING"
        support.requests(id) shouldBe before
    }

    /** A criação que passa do prazo de leitura: resultado incerto, a marca fica e a tentativa conta. */
    private fun uncertainSend(
        id: CardAuthorizationId,
        reference: String,
    ) {
        val before = FakePspServed.count("POST", ORDERS)
        TerminalOperationTestSupport.stubCreate(reference, order(reference), delayMs = PAST_READ_TIMEOUT_DELAY_MS)
        sender.send(support.requestId(id)) shouldBe
            RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", now() + ONE_MINUTE)
        FakePspServed.await("POST", ORDERS, before + 1)
        requestStore.find(support.requestId(id))?.inFlight shouldBe true
    }

    private fun TerminalAuthorizationTestSupport.creations(reference: String): Int =
        TerminalOperationTestSupport(payments, jdbc).creations(reference)

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val REFERENCE_LENGTH = 32
        val ONE_MINUTE: Duration = Duration.ofMinutes(1)
    }
}
