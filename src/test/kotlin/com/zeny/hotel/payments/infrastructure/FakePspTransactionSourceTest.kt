package com.zeny.hotel.payments.infrastructure

import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness.Companion.E2E_1
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness.Companion.SAMPLE
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness.Companion.cardItem
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness.Companion.pixItem
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** A porta `TransactionSource` do `FAKE_PSP` contra o WireMock (D2 da E05 do M7), sem Spring. */
class FakePspTransactionSourceTest {
    private val harness = FakePspTransactionHarness()
    private val from = Instant.parse("2026-12-01T03:00:00Z")
    private val to = Instant.parse("2026-12-02T03:00:00Z")
    private val correlation = "0193f7a2-1111-7000-8000-000000000005"

    @BeforeEach
    fun clean() = FakePspTestServer.reset()

    @AfterEach
    fun cleanAfter() = FakePspTestServer.reset()

    @Test
    fun `le duas paginas de Pix e uma de cartao, com o periodo na consulta`() {
        FakePspTransactionHarness.stubSample(harness)

        val transactions = harness.provider.transactions(from, to, correlation)

        // O Pix sem txid entra sem ourReference; o cartao estornado entra com o valor original; o recusado fica fora.
        transactions shouldContainExactly SAMPLE
        FakePspTestServer.server.verify(
            getRequestedFor(urlPathEqualTo("${FakePspTestServer.BASE_PATH}/pix"))
                .withQueryParam("inicio", equalTo("2026-12-01T03:00:00Z"))
                .withQueryParam("fim", equalTo("2026-12-02T03:00:00Z")),
        )
        FakePspTestServer.server.verify(
            getRequestedFor(urlPathEqualTo("${FakePspTestServer.BASE_PATH}/v1/payments/search"))
                .withQueryParam("begin_date", equalTo("2026-12-01T03:00:00Z"))
                .withQueryParam("end_date", equalTo("2026-12-02T03:00:00Z")),
        )
        harness.calls.map { it.operation }.toSet() shouldBe setOf("transactions")
        harness.calls.map { it.correlationRef }.toSet() shouldBe setOf(correlation)
        harness.calls.size shouldBe 3
    }

    @Test
    fun `periodo sem transacoes devolve lista vazia`() {
        harness.stubPixPage(0, 0, emptyList())
        harness.stubCardPage(0, 0, emptyList())

        harness.provider.transactions(from, to, correlation).shouldBeEmpty()
    }

    @Test
    fun `campo obrigatorio fora do formato falha a leitura inteira`() {
        harness.stubPixPage(0, 1, listOf(pixItem(E2E_1, "10.00", "2026-12-01T13:05:00Z")))
        harness.stubCardPage(0, 1, listOf(cardItem("PAY0001", "approved", "10,00", "2026-12-01T14:00:00Z")))

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `endToEndId fora do padrao falha a leitura`() {
        harness.stubPixPage(0, 1, listOf(pixItem("E123", "10.00", "2026-12-01T13:05:00Z")))
        harness.stubCardPage(0, 0, emptyList())

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `horario do cartao aprovado ausente falha a leitura`() {
        harness.stubPixPage(0, 0, emptyList())
        harness.stubCardPage(0, 1, listOf(cardItem("PAY0001", "approved", "10.00", null)))

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `mais de 50 paginas de Pix falha sem resultado parcial`() {
        harness.stubPixPage(0, 51, listOf(pixItem(E2E_1, "10.00", "2026-12-01T13:05:00Z")))
        harness.stubCardPage(0, 0, emptyList())

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `mais de 50 paginas de cartao falha`() {
        harness.stubPixPage(0, 0, emptyList())
        harness.stubCardPage(0, 5001, listOf(cardItem("PAY0001", "approved", "10.00", "2026-12-01T14:00:00Z")))

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `exatamente 50 paginas e aceito`() {
        repeat(50) { harness.stubPixPage(it, 50, emptyList()) }
        harness.stubCardPage(0, 0, emptyList())

        harness.provider.transactions(from, to, correlation).shouldBeEmpty()
    }

    @Test
    fun `prazo total estourado falha a leitura`() {
        val deadline = Duration.ofSeconds(5)
        val slow =
            FakePspTransactionHarness(
                PaymentsProperties(reconciliation = PaymentsProperties.Reconciliation(readDeadline = deadline)),
            )
        slow.stubPixPage(0, 2, listOf(pixItem(E2E_1, "10.00", "2026-12-01T13:05:00Z")), delayMs = 3_000)
        slow.stubPixPage(1, 2, emptyList(), delayMs = 3_000)
        slow.stubCardPage(0, 0, emptyList())

        shouldThrow<PaymentProviderException> { slow.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.UNAVAILABLE
    }

    @Test
    fun `falha do servidor do provedor falha a leitura`() {
        FakePspTestServer.stubAny(503)

        shouldThrow<PaymentProviderException> { harness.provider.transactions(from, to, correlation) }
            .failure shouldBe ProviderFailure.SERVER_ERROR
    }
}
