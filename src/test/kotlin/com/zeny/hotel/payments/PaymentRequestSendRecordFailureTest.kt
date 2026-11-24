package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.domain.ProviderRequestStatus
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
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * A gravação do resultado do envio que lança (D3 da E02 do M7): o envio grava `INTERNAL_ERROR` temporária, com a marca
 * e uma tentativa gasta, numa transação própria. A próxima execução concilia pela consulta, nunca cria de novo, e cada
 * gravação que lança gasta mais uma tentativa (o pedido chega a `FAILED` em vez de consultar para sempre).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestSendRecordFailureTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired transactions: TransactionTemplate,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
    @Autowired store: PaymentProviderRequestStore,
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
    fun `a result whose recording throws counts as a temporary INTERNAL_ERROR with the mark, without a second PUT`() {
        val charge = fixtures.charge()
        // A cobrança já tem copia-e-cola gravado: a gravação do SENT, que o insere de novo, lança.
        jdbc
            .sql(
                "INSERT INTO payments.pix_charge (intent_id, copy_and_paste, created_at) " +
                    "VALUES (:intent, '00020126-gravado-antes', now())",
            ).param("intent", charge.intent.id.value)
            .update()
        FakePspTestServer.stubCreateCharge(charge.txid, AMOUNT)

        sender.send(charge.id) shouldBe RequestSendOutcome.Retrying("INTERNAL_ERROR", fixtures.now() + ONE_MINUTE)

        val first = fixtures.row(charge.id)
        first.status shouldBe ProviderRequestStatus.PENDING
        first.attempts shouldBe 1
        first.lastFailure shouldBe "INTERNAL_ERROR"
        first.inFlight shouldBe true
        first.claimToken shouldBe null
        FakePspServed.count("PUT", charge.path) shouldBe 1

        clock.advance(ONE_MINUTE)
        FakePspServed.stub("GET", charge.path, OK, FakePspTestServer.charge(charge.txid, "ATIVA", AMOUNT))

        sender.send(charge.id) shouldBe
            RequestSendOutcome.Retrying("INTERNAL_ERROR", fixtures.now() + Duration.ofMinutes(2))

        val second = fixtures.row(charge.id)
        second.attempts shouldBe 2
        second.inFlight shouldBe true
        FakePspServed.count("GET", charge.path) shouldBe 1
        FakePspServed.count("PUT", charge.path) shouldBe 1
    }

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val OK = 200
        val ONE_MINUTE: Duration = Duration.ofMinutes(1)
    }
}
