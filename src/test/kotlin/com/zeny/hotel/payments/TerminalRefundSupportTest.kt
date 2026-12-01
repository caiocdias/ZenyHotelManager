package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.TerminalOperationChecks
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

/**
 * `PaymentsApi.refundSupport` da venda Smart POS (E24 do M7): confirmada, não segura e com o provedor conectado,
 * `SUPPORTED`; sem conexão do provedor, `PROVIDER_NOT_CONFIGURED`; segura, `NOT_SUPPORTED`. O TEF, o `MANUAL` e o Pix
 * estão no [RefundSupportTest].
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT])
class TerminalRefundSupportTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired checks: TerminalOperationChecks,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    private val support = TerminalRefundTestSupport(payments, checks, jdbc, clock)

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
    fun `a confirmed Smart POS sale with a connected provider is supported`() {
        payments.refundSupport(support.confirmedSale().intentId) shouldBe RefundSupport.SUPPORTED
    }

    @Test
    fun `a confirmed Smart POS sale without a provider connection is provider not configured`() {
        val sale = support.confirmedSale()
        jdbc.resetFakePspSettings()

        payments.refundSupport(sale.intentId) shouldBe RefundSupport.PROVIDER_NOT_CONFIGURED
    }

    @Test
    fun `a held Smart POS sale is not supported`() {
        val sale = support.confirmedSale()
        support.hold(sale.intentId)

        payments.refundSupport(sale.intentId) shouldBe RefundSupport.NOT_SUPPORTED
    }

    @Test
    fun `a Smart POS sale that is not confirmed is not supported`() {
        payments.refundSupport(support.terminals.sent().intentId) shouldBe RefundSupport.NOT_SUPPORTED
    }
}
