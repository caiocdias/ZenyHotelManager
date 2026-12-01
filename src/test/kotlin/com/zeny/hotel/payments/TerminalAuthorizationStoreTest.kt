package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.application.TerminalAuthorizationStore
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.util.UUID

/**
 * A persistência da `terminal_authorization` que a verificação da Task 3 consome (D6 e D10 da E23 do M7): o aviso de
 * uma order marca só a pré-autorização do provedor cujo pedido de início gravou aquela order, e as verificações
 * devidas seguem a cadência (só o aviso ou a janela passada, sem o polling) e nunca incluem a segura.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
class TerminalAuthorizationStoreTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val store: TerminalAuthorizationStore,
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
    fun `an order notice marks only the authorization whose start request recorded that order`() {
        val sent = sentAuthorization()
        val unsent = support.start()
        val now = clock.instant()

        store.markRequested(FAKE_PSP, sent.second, now) shouldBe listOf(sent.first)

        store.markRequested(FAKE_PSP, "ORD" + "Z".repeat(ORDER_SUFFIX), now) shouldBe emptyList()
        store.markRequested(PaymentProviderCode("OTHER"), sent.second, now) shouldBe emptyList()
        jdbc
            .sql("SELECT requested_at IS NOT NULL FROM payments.terminal_authorization WHERE authorization_id = :id")
            .param("id", unsent.value)
            .query(Boolean::class.java)
            .single() shouldBe false
    }

    @Test
    fun `a held authorization is neither marked nor due`() {
        val sent = sentAuthorization()
        store.hold(sent.first, TerminalHoldReason.MISMATCH) shouldBe true
        store.hold(sent.first, TerminalHoldReason.UNKNOWN_STATE) shouldBe false

        store.markRequested(FAKE_PSP, sent.second, clock.instant()) shouldBe emptyList()
        clock.ahead(Duration.ofMinutes(10)) {
            store.dueChecks(clock.instant(), LIMIT, polling = true, lateSince = clock.instant()).contains(
                sent.first,
            ) shouldBe false
        }
    }

    @Test
    fun `the due checks follow the cadence, the notice and the window`() {
        val id = support.start(expiresIn = Duration.ofMinutes(2))
        val now = clock.instant()

        store.dueChecks(now, LIMIT, polling = true, lateSince = now).contains(id) shouldBe false

        clock.ahead(Duration.ofSeconds(31)) {
            val later = clock.instant()
            store.dueChecks(later, LIMIT, polling = true, lateSince = later).contains(id) shouldBe true
            // Sem o polling, sem aviso e com a janela aberta, ela não é devida.
            store.dueChecks(later, LIMIT, polling = false, lateSince = later).contains(id) shouldBe false
        }
        clock.ahead(Duration.ofMinutes(3)) {
            val later = clock.instant()
            // Com a janela passada, é devida mesmo sem o polling.
            store.dueChecks(later, LIMIT, polling = false, lateSince = later).contains(id) shouldBe true
        }
    }

    /** Uma pré-autorização com o pedido `SENT` e a order de id próprio gravada como id remoto. */
    private fun sentAuthorization(): Pair<CardAuthorizationId, String> {
        val id = support.start()
        val reference = support.reference(id)
        val orderId =
            "ORD" +
                UUID
                    .randomUUID()
                    .toString()
                    .filter { it.isLetterOrDigit() }
                    .uppercase()
                    .take(ORDER_SUFFIX)
        TerminalOperationTestSupport.stubCreate(reference, order(reference, id = orderId))
        payments.sendCardAuthorization(id).requestStatus shouldBe TerminalOperationRequestStatus.SENT
        return id to orderId
    }

    private companion object {
        const val LIMIT = 1000
        const val ORDER_SUFFIX = 20
    }
}
