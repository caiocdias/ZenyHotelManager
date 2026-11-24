package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.ProviderRequestHandlers
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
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

/**
 * O lote do envio (`sendDue`, E14 do M7) com um provedor cuja conexão não pode ser lida: a falha de um provedor não
 * pode impedir o envio dos pedidos devidos dos outros ("cada pedido é isolado"). Em classe própria, sem avançar o
 * relógio: enquanto este teste documentar o defeito (vermelho), o Gradle o roda primeiro, e ele não pode deixar no
 * banco compartilhado chamadas ao provedor com data futura.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestSendDueIsolationTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val integrated: IntegratedPaymentProviders,
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val handlers: ProviderRequestHandlers,
    @Autowired private val properties: PaymentsProperties,
    @Autowired transactions: TransactionTemplate,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
    @Autowired intents: PaymentIntentStore,
) : FakePspIntegrationTest() {
    private val fixtures = PaymentRequestSendFixtures(intents, refunds, requests, store, transactions, jdbc, clock)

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
    fun `a provider whose connection cannot be read does not stop the due requests of the others`() {
        val charge = fixtures.charge()
        FakePspTestServer.stubCreateCharge(charge.txid, PaymentRequestSendFixtures.AMOUNT)
        val other = PaymentProviderCode("OTHER_PSP")
        val fake = checkNotNull(integrated.of(PaymentRequestSendFixtures.FAKE_PSP))
        val withOther =
            IntegratedPaymentProviders(
                listOf(
                    object : IntegratedPaymentProvider {
                        override val code = other
                        override val allowsProduction = false
                    },
                    fake,
                ),
            )
        val failingForOther =
            PaymentProviderConnectionSource { code ->
                check(code != other) { "leitura da configuração do OTHER_PSP falhou" }
                connections.current(code)
            }
        val mixed = PaymentRequestSender(store, failingForOther, withOther, recorder, handlers, clock, properties)

        val run = runCatching { mixed.sendDue() }

        withClue("sendDue lançou ${run.exceptionOrNull()}") { run.isSuccess shouldBe true }
        fixtures.row(charge.id).status shouldBe ProviderRequestStatus.SENT
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }
}
