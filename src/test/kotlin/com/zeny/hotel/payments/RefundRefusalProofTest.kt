package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.RefundObservation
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
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * A prova da recusa de uma devolução (E32 do M7), que o `billing` exige para o reembolso manual de um recebimento
 * integrado: só a devolução `FAILED` com a recusa definitiva do provedor ou a dispensa provada do pedido, e sem a
 * divergência de devolução feita depois da recusa. O vencimento do estorno TEF e o pedido nunca enviado sem conexão
 * não provam (o dinheiro pode ter saído no terminal, ou a devolução integrada volta a valer com a conexão).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, RefundEventsTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do apoio
class RefundRefusalProofTest(
    @Autowired private val refunds: PaymentRefunds,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
    @Autowired intents: PaymentIntentStore,
    @Autowired events: RefundEvents,
) : FakePspIntegrationTest() {
    private val fixtures = RefundCheckTestFixtures(payments, intents, transactions, jdbc, clock, events)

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

    private fun failedWith(code: String): UUID {
        val refund = fixtures.requested()
        refunds.fail(refund.id, code, fixtures.now())
        return refund.id
    }

    @Test
    fun `a definitive refusal or a proven dismissal proves the refusal`() {
        listOf("PROVIDER_NOT_DONE", "TEF_REFUND_DECLINED", "REQUEST_DISMISSED").forEach { code ->
            withClue(code) { payments.refundRefusalProven(failedWith(code)) shouldBe true }
        }
    }

    @Test
    fun `an expired TEF refund, a never sent one or an unknown code proves nothing`() {
        listOf("TEF_REFUND_EXPIRED", "REQUEST_NOT_SENT", "OTHER_CODE").forEach { code ->
            withClue(code) { payments.refundRefusalProven(failedWith(code)) shouldBe false }
        }
    }

    @Test
    fun `a refund requested or confirmed, or unknown, proves nothing`() {
        val requested = fixtures.requested()
        val confirmed = fixtures.requested()
        refunds.apply(confirmed.id, RefundObservation.Refunded, fixtures.now())

        payments.refundRefusalProven(requested.id) shouldBe false
        payments.refundRefusalProven(confirmed.id) shouldBe false
        payments.refundRefusalProven(UUID.randomUUID()) shouldBe false
    }

    @Test
    fun `a refund seen refunded after the refusal no longer proves the refusal`() {
        val refund = failedWith("PROVIDER_NOT_DONE")
        payments.refundRefusalProven(refund) shouldBe true

        refunds.apply(refund, RefundObservation.Refunded, fixtures.now())

        payments.refundRefusalProven(refund) shouldBe false
    }
}
