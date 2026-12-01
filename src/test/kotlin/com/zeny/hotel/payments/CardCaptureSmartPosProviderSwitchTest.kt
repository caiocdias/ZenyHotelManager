package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CardCaptureSmartPosTestSupport.Companion.TOTAL
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.order
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doReturn
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean

/**
 * A captura e a liberação Smart POS seguem o provedor que criou a order da pré-autorização, não a seleção atual de
 * `zeny.payments.card-provider` (D4 e D6 da E26 do M7, RF-PAG-06), ponta a ponta pela [PaymentsApi]: depois da
 * pré-autorização, a seleção passa a não ter provedor de cartão (o que a propriedade vazia faz no boot: `card()` nulo)
 * e mesmo assim a captura é iniciada, enviada e confirmada pelo `FAKE_PSP`, e a liberação também.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties =
        [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT, "zeny.payments.tef.enabled=false"],
)
class CardCaptureSmartPosProviderSwitchTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal") // o Spring troca o bean pelo espião
    @MockitoSpyBean
    private lateinit var providers: PaymentProviders

    private val support = CardCaptureSmartPosTestSupport(payments, jdbc, checks)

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

    /** A seleção trocada depois da pré-autorização: nenhum provedor de cartão para as operações novas. */
    private fun unselectCardProvider() {
        doReturn(null).`when`(providers).card()
        providers.card().shouldBeNull()
        // Uma pré-autorização nova já não começa: a troca vale para as operações novas.
        shouldThrow<BusinessRuleException> { support.authorizations.start() }.code shouldBe
            PaymentsErrorCodes.PAYMENT_CARD_PROVIDER_NOT_CONFIGURED
    }

    @Test
    fun `the capture is started, sent and confirmed by the provider of the authorization after the switch`() {
        val authorized = support.authorized()
        unselectCardProvider()

        val view = support.capture(authorized)
        support.stubCapture(authorized, 200, support.capturedOrder(authorized))
        payments.sendCardCapture(view.intentId)
        support.authorizations.stubOrder(authorized.orderId, support.capturedOrder(authorized))

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        payments.intent(view.intentId)?.provider shouldBe FAKE_PSP
        payments.intent(view.intentId)?.status shouldBe PaymentIntentStatus.SUCCEEDED
        support.captures(authorized) shouldBe 1
        support.capturedAndReleased(authorized.id) shouldBe (Money.of("300.00") to Money.of("200.00"))
    }

    @Test
    fun `the release is requested, sent and confirmed by the provider of the authorization after the switch`() {
        val authorized = support.authorized()
        unselectCardProvider()
        val canceled = order(authorized.reference, "canceled", authorized.orderId, amount = TOTAL)

        payments.releaseCardAuthorization(authorized.id)
        support.authorizations.stubCancel(authorized.orderId, 200, canceled)
        payments.sendCardAuthorizationRelease(authorized.id).releaseStatus shouldBe
            TerminalOperationRequestStatus.SENT
        support.authorizations.stubOrder(authorized.orderId, canceled)

        checks.check(authorized.id) shouldBe TerminalCheckOutcome.Confirmed
        support.authorizations.statusOf(authorized.id) shouldBe "RELEASED"
        support.authorizations.cancels(authorized.orderId) shouldBe 1
    }
}
