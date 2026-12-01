package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.CardAuthorizations
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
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
 * O início da pré-autorização no Smart POS (D6, D7 e D11 da E23 do M7) pela [PaymentsApi], contra o `FAKE_PSP`: nasce
 * `PENDING` com o apelido, a janela de `zeny.payments.smart-pos.intent-validity` (ou a pedida), a linha do terminal e
 * um único pedido de início, tudo na mesma transação e sem chamar o provedor; as recusas da D11 não gravam nada; e o
 * job do TEF não vence a pendente de janela passada (a verificação é quem vence, com prova), nem
 * `CardAuthorizations.expire`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL])
@Suppress("LongParameterList") // os beans do início e do apoio
class CardAuthorizationSmartPosStartTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val requestStore: PaymentProviderRequestStore,
    @Autowired private val job: TefExpiryJob,
    @Autowired private val authorizations: CardAuthorizations,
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
    fun `a Smart POS authorization is born PENDING with the alias, the window and a single request`() {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)

        val id = support.start(amount = "75.50")

        val view = payments.cardAuthorization(id).shouldNotBeNull()
        view.mode shouldBe CardMode.SMART_POS
        view.status shouldBe CardAuthorizationStatus.PENDING
        view.amount shouldBe Money.of("75.50")
        view.reportExpiresAt shouldBe now + Duration.ofMinutes(5)
        view.validUntil.shouldBeNull()
        view.terminalId.shouldBeNull()
        view.nsu.shouldBeNull()
        val row =
            jdbc
                .sql(
                    "SELECT terminal_alias, terminal_ref, next_check_at, checks, held_reason " +
                        "FROM payments.terminal_authorization WHERE authorization_id = :id",
                ).param("id", id.value)
                .query { rs, _ ->
                    listOf(
                        rs.getString("terminal_alias"),
                        rs.getString("terminal_ref"),
                        rs.getObject("next_check_at", java.time.OffsetDateTime::class.java).toInstant(),
                        rs.getInt("checks"),
                        rs.getString("held_reason"),
                    )
                }.single()
        row shouldBe
            listOf(
                TerminalOperationTestSupport.ALIAS,
                TerminalOperationTestSupport.TERMINAL,
                now + Duration.ofSeconds(30),
                0,
                null,
            )
        support.requests(id) shouldBe 1
        val request = requestStore.find(support.requestId(id)).shouldNotBeNull()
        request.operation shouldBe ProviderRequestOperation.START_TERMINAL_AUTHORIZATION
        request.status shouldBe ProviderRequestStatus.PENDING
        request.provider shouldBe FAKE_PSP
        request.paymentIntentId.shouldBeNull()
        request.cardAuthorizationId shouldBe id
        request.idempotencyReference shouldMatch Regex("^[a-z]{32}$")
        payments.cardAuthorizationTerminal(id) shouldBe
            CardAuthorizationTerminalView(
                id,
                TerminalOperationTestSupport.ALIAS,
                TerminalOperationRequestStatus.PENDING,
                held = false,
            )
        // Nada saiu: o envio é depois do commit.
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `an alias with underscore resolves to its own terminal and the window is the one asked for`() {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)

        val id = support.start(alias = TerminalOperationTestSupport.SECOND_ALIAS, expiresIn = Duration.ofMinutes(30))

        payments.cardAuthorization(id)?.reportExpiresAt shouldBe now + Duration.ofMinutes(30)
        jdbc
            .sql("SELECT terminal_ref FROM payments.terminal_authorization WHERE authorization_id = :id")
            .param("id", id.value)
            .query(String::class.java)
            .single() shouldBe TerminalOperationTestSupport.SECOND_TERMINAL
        payments.cardAuthorizationTerminal(id)?.terminal shouldBe TerminalOperationTestSupport.SECOND_ALIAS
    }

    @Test
    fun `the refusals of the start write nothing`() {
        val refusals =
            mapOf<String, () -> Any?>(
                "no terminal" to { payments.startCardAuthorization(request(terminal = null)) },
                "a blank terminal" to { payments.startCardAuthorization(request(terminal = " ")) },
                "a TEF authorization with a terminal" to {
                    payments.startCardAuthorization(request(mode = CardMode.TEF))
                },
                "an amount of zero" to { payments.startCardAuthorization(request(amount = "0.00")) },
                "a window under 1 minute" to {
                    payments.startCardAuthorization(request(expiresIn = Duration.ofSeconds(59)))
                },
                "a window over 60 minutes" to {
                    payments.startCardAuthorization(request(expiresIn = Duration.ofMinutes(61)))
                },
                "an unknown alias" to { payments.startCardAuthorization(request(terminal = "NOPE")) },
            )
        val expected =
            mapOf(
                "no terminal" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "a blank terminal" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "a TEF authorization with a terminal" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "an amount of zero" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "a window under 1 minute" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "a window over 60 minutes" to PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
                "an unknown alias" to PaymentsErrorCodes.CARD_TERMINAL_UNKNOWN,
            )
        val before = support.rows() to support.requestRows()

        refusals.forEach { (name, start) ->
            withClue(name) {
                shouldThrow<InvalidInputException> { start() }.code shouldBe expected.getValue(name)
            }
        }

        (support.rows() to support.requestRows()) shouldBe before
    }

    @Test
    fun `without a connected card provider the start is refused with PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`() {
        jdbc.resetFakePspSettings()
        val before = support.rows() to support.requestRows()

        shouldThrow<BusinessRuleException> { payments.startCardAuthorization(request()) }.code shouldBe
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED

        (support.rows() to support.requestRows()) shouldBe before
    }

    @Test
    fun `the TEF job does not expire a pending Smart POS authorization and expire refuses it`() {
        val smartPos = support.start(expiresIn = Duration.ofMinutes(1))
        clock.ahead(Duration.ofMinutes(10)) {
            job.run()

            support.statusOf(smartPos) shouldBe "PENDING"
            authorizations.overdue(clock.instant(), OVERDUE_LIMIT).contains(smartPos) shouldBe false
            authorizations.expire(smartPos) shouldBe false
            support.statusOf(smartPos) shouldBe "PENDING"
        }
    }

    private fun request(
        amount: String = TerminalOperationTestSupport.AMOUNT,
        mode: CardMode = CardMode.SMART_POS,
        terminal: String? = TerminalOperationTestSupport.ALIAS,
        expiresIn: Duration? = null,
    ) = CardAuthorizationRequest(
        PaymentPurpose("test.deposit"),
        PaymentTarget("test.target", UuidV7.generate()),
        Money.of(amount),
        mode,
        expiresIn,
        terminal,
    )

    private companion object {
        const val OVERDUE_LIMIT = 1000
    }
}
