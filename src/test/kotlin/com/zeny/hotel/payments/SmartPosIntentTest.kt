package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.TerminalOperationStore
import com.zeny.hotel.payments.application.TerminalOperations
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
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
 * A intenção Smart POS (D1 e D2 da E18 do M7) pela [PaymentsApi], contra o `FAKE_PSP`: nasce `PENDING` com a validade,
 * a referência do servidor, a linha da operação (apelido e id do terminal resolvido) e um único pedido, tudo na mesma
 * transação; sem provedor de cartão ou conexão, apelido desconhecido, validade fora da faixa e a combinação errada de
 * modo e terminal são recusados sem gravar nada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans da intenção e do apoio
class SmartPosIntentTest(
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
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val audit: AuditContext,
    @Autowired private val currentActor: CurrentActor,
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
    fun `a Smart POS intent is born pending with the operation row and a single request`() {
        val now = now()

        val view = support.start(amount = "75.50")

        view.mode shouldBe CardMode.SMART_POS
        view.status shouldBe PaymentIntentStatus.PENDING
        view.amount shouldBe Money.of("75.50")
        view.expiresAt shouldBe now + Duration.ofMinutes(5)
        val intent = payments.intent(view.intentId).shouldNotBeNull()
        intent.provider shouldBe FAKE_PSP
        intent.status shouldBe PaymentIntentStatus.PENDING
        intent.expiresAt shouldBe view.expiresAt
        intent.providerReference.shouldNotBeNull() shouldMatch Regex("^[a-z]{32}$")
        val row = operationRow(view.intentId)
        row.alias shouldBe TerminalOperationTestSupport.ALIAS
        row.ref shouldBe TerminalOperationTestSupport.TERMINAL
        row.nextCheckAt shouldBe now + Duration.ofSeconds(30)
        row.checks shouldBe 0
        val request = requestStore.find(support.requestId(view.intentId)).shouldNotBeNull()
        request.operation shouldBe ProviderRequestOperation.START_TERMINAL_OPERATION
        request.status shouldBe ProviderRequestStatus.PENDING
        request.provider shouldBe FAKE_PSP
        request.idempotencyReference shouldBe intent.providerReference
        payments.terminalOperation(view.intentId) shouldBe
            TerminalOperationView(
                view.intentId,
                TerminalOperationTestSupport.ALIAS,
                TerminalOperationRequestStatus.PENDING,
                held = false,
            )
        // Nada saiu: o envio é depois do commit.
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `an alias with underscore resolves to its own terminal and the trail carries the mode`() {
        val view = support.start(alias = TerminalOperationTestSupport.SECOND_ALIAS)

        operationRow(view.intentId).ref shouldBe TerminalOperationTestSupport.SECOND_TERMINAL
        val trail =
            PaymentIntentFixtures(intents, transactions, jdbc).trail("payments.card.start", view.intentId.value)
        trail.single().after.shouldNotBeNull() shouldContain "SMART_POS"
    }

    @Test
    fun `an unknown unselected or unconnected provider is refused with PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`() {
        jdbc.resetFakePspSettings()
        val request = request()

        shouldThrow<BusinessRuleException> { payments.startCardIntent(request) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
        written(request.target.id) shouldBe 0

        iam.enableFakePsp()
        val unselected = terminalOperationsWith(PaymentProviders(emptyList(), emptyList()))
        shouldThrow<BusinessRuleException> {
            transactions.execute { unselected.start(request, Duration.ofMinutes(5)) }
        }.code shouldBe PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
        written(request.target.id) shouldBe 0
    }

    @Test
    fun `an alias outside the configuration is refused with 400 CARD_TERMINAL_UNKNOWN on the terminal field`() {
        listOf("POS-9", "pos-1", " POS-1").forEach { alias ->
            withClue("[$alias]") {
                val request = request(alias = alias)
                val refused = shouldThrow<InvalidInputException> { payments.startCardIntent(request) }
                refused.code shouldBe PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN
                refused.violations.map { it.field to it.code } shouldBe
                    listOf("terminal" to PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN.value)
                written(request.target.id) shouldBe 0
            }
        }
    }

    @Test
    fun `the card terminals are the configured aliases, never the remote ids, and none without a connected provider`() {
        payments.cardTerminals() shouldBe
            listOf(
                CardTerminalView(TerminalOperationTestSupport.ALIAS),
                CardTerminalView(TerminalOperationTestSupport.SECOND_ALIAS),
            )

        jdbc.resetFakePspSettings()
        payments.cardTerminals() shouldBe emptyList()

        iam.enableFakePsp()
        terminalOperationsWith(PaymentProviders(emptyList(), emptyList())).cardTerminals() shouldBe emptyList()
    }

    @Test
    fun `TEF with a terminal or Smart POS without one is refused with PAYMENT_INTENT_INVALID`() {
        val tefWithTerminal = request(mode = CardMode.TEF)
        listOf(tefWithTerminal, request(alias = null), request(alias = "")).forEach { request ->
            shouldThrow<InvalidInputException> { payments.startCardIntent(request) }.code shouldBe
                PaymentsErrorCodes.PAYMENT_INTENT_INVALID
            written(request.target.id) shouldBe 0
        }
    }

    @Test
    fun `the validity goes from one to sixty minutes and the default is the Smart POS one`() {
        listOf(Duration.ZERO, Duration.ofSeconds(59), Duration.ofMinutes(61)).forEach { expiresIn ->
            withClue(expiresIn) {
                val request = request(expiresIn = expiresIn)
                shouldThrow<InvalidInputException> { payments.startCardIntent(request) }.code shouldBe
                    PaymentsErrorCodes.PAYMENT_INTENT_INVALID
                written(request.target.id) shouldBe 0
            }
        }
        listOf(Duration.ofMinutes(1), Duration.ofMinutes(60)).forEach { expiresIn ->
            withClue(expiresIn) {
                payments.startCardIntent(request(expiresIn = expiresIn)).expiresAt shouldBe now() + expiresIn
            }
        }
    }

    @Test
    fun `a non positive amount is refused and nothing is written`() {
        val request = request(amount = "0.00")

        shouldThrow<InvalidInputException> { payments.startCardIntent(request) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_INTENT_INVALID
        written(request.target.id) shouldBe 0
    }

    private fun terminalOperationsWith(providers: PaymentProviders) =
        TerminalOperations(
            intents,
            operations,
            requests,
            sender,
            providers,
            connections,
            properties,
            audit,
            currentActor,
            clock,
        )

    private fun request(
        mode: CardMode = CardMode.SMART_POS,
        alias: String? = TerminalOperationTestSupport.ALIAS,
        expiresIn: Duration? = null,
        amount: String = TerminalOperationTestSupport.AMOUNT,
    ) = CardIntentRequest(
        PaymentPurpose("test.payment"),
        PaymentTarget("test.target", UuidV7.generate()),
        Money.of(amount),
        mode,
        expiresIn,
        alias,
    )

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Quantas linhas (intenção, operação, pedido) o alvo deixou: nada, nos recusados. */
    private fun written(target: UUID): Long =
        jdbc
            .sql(
                "SELECT (SELECT count(*) FROM payments.payment_intent WHERE target_id = :target) + " +
                    "(SELECT count(*) FROM payments.terminal_operation o JOIN payments.payment_intent i " +
                    "ON i.id = o.intent_id WHERE i.target_id = :target) + " +
                    "(SELECT count(*) FROM payments.provider_request r JOIN payments.payment_intent i " +
                    "ON i.id = r.payment_intent_id WHERE i.target_id = :target)",
            ).param("target", target)
            .query(Long::class.java)
            .single()

    private data class OperationRow(
        val alias: String,
        val ref: String,
        val nextCheckAt: Instant,
        val checks: Int,
    )

    private fun operationRow(id: PaymentIntentId): OperationRow =
        jdbc
            .sql(
                "SELECT terminal_alias, terminal_ref, next_check_at, checks FROM payments.terminal_operation " +
                    "WHERE intent_id = :id",
            ).param("id", id.value)
            .query { rs, _ ->
                OperationRow(
                    rs.getString("terminal_alias"),
                    rs.getString("terminal_ref"),
                    rs.getTimestamp("next_check_at").toInstant(),
                    rs.getInt("checks"),
                )
            }.single()
}
