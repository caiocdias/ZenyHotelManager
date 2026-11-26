package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.ReceiptRequestCharges
import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PixChargeView
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.NotFoundException
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper

/**
 * Ataque do testador de etapa ao [ReceiptRequestCharges] (D2 da E15 do M7; lacuna da revisão final): com o envio e a
 * releitura falhando, o `fallback` (o pedido como saiu de `request`) volta, o envio usa a intenção dele sem reler, e
 * o log só traz as classes; sem `fallback`, a falha da releitura sobe. No mesmo contexto do [ReceiptRequestsApiTest].
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestChargesFallbackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val service: ReceiptRequestService,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `with the send and the reread failing the fallback is returned and only the classes are logged`(
        output: CapturedOutput,
    ): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            val fallback = service.reread(ReceiptRequestId(request))
            val sent = mutableListOf<PaymentIntentId>()
            val exploding =
                object : PaymentsApi by payments {
                    override fun sendPixCharge(intentId: PaymentIntentId): PixChargeView {
                        sent += intentId
                        error("falha do envio $MARKER")
                    }
                }
            val charges = ReceiptRequestCharges(exploding, service)
            val missing = ReceiptRequestId(UuidV7.generate())

            charges.send(missing, fallback) shouldBe fallback

            sent shouldBe listOf(PaymentIntentId(fallback.paymentIntentId))
            output.all shouldContain "releitura falhou"
            output.all shouldContain NotFoundException::class.java.simpleName
            output.all shouldNotContain MARKER
            output.all shouldNotContain "não encontrado nesta conta"

            shouldThrow<NotFoundException> { charges.send(missing) }
            sent.size shouldBe 1
        }

    private companion object {
        const val MARKER = "Marcador-fallback-5521"
    }
}
