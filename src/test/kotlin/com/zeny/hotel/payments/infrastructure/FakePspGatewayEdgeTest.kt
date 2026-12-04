package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.payments.infrastructure.wire.readTree
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * Bordas do `FAKE_PSP` que o [FakePspGatewayTest] não cobre (E01 do M7, D5 e parsing de entrada não confiável): o
 * host que não conecta ou não existe (nada saiu: `UNAVAILABLE`, mesmo numa escrita), a URL base com esquema que não é
 * HTTP (`INTERNAL_ERROR`, nada sai) e a resposta acima de 1 MiB, que falha fechado mesmo quando o primeiro MiB parece
 * uma resposta válida.
 */
class FakePspGatewayEdgeTest {
    private val calls = mutableListOf<PaymentIntegrationCall>()
    private var connection: PaymentProviderConnection = connectionTo(FakePspTestServer.baseUrl)

    private val log =
        object : PaymentIntegrationLog {
            override fun record(call: PaymentIntegrationCall) {
                calls += call
            }

            override fun lastSuccessAt(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): Instant? = null

            override fun lastFailure(
                code: PaymentProviderCode,
                environment: PaymentProviderEnvironment,
            ): PaymentProviderLastFailure? = null
        }

    private val provider = FakePspPaymentProvider({ connection }, log)
    private val txid = PaymentIdentifiers.newServerReference()
    private val refundId = PaymentIdentifiers.newServerReference()
    private val endToEndId = "E12345678202611211005abcdefghijk"
    private val amount = Money.of(BigDecimal("150.00"))
    private val correlation = "0193f7a2-1111-7000-8000-000000000002"

    private val operations: List<Pair<String, () -> Any>> =
        listOf(
            "createCharge" to { provider.createCharge(NewPixCharge(txid, amount, Duration.ofHours(1), correlation)) },
            "charge" to { provider.charge(txid, correlation) },
            "refund" to { provider.refund(NewProviderRefund(endToEndId, refundId, amount, correlation)) },
            "refundStatus" to { provider.refundStatus(endToEndId, refundId, correlation) },
        )

    @BeforeEach
    fun resetServer() {
        FakePspTestServer.reset()
    }

    private fun failureOf(operation: () -> Any): PaymentProviderException {
        val e = shouldThrow<PaymentProviderException> { operation() }
        e.cause.shouldBeNull()
        return e
    }

    @Test
    fun `a host that does not connect in time is UNAVAILABLE even for a write, never UNKNOWN_OUTCOME`() {
        // Endereço não roteável (TEST-NET-1, RFC 5737): a conexão nunca se completa.
        connection = connectionTo("http://192.0.2.1:81/psp/v2", connectTimeout = Duration.ofMillis(300))

        for ((name, operation) in operations) {
            calls.clear()
            withClue(name) {
                val e = failureOf(operation)
                e.failure shouldBe ProviderFailure.UNAVAILABLE
                e.httpStatus.shouldBeNull()
                calls.single().outcome shouldBe "UNAVAILABLE"
            }
        }
    }

    @Test
    fun `an unknown host is UNAVAILABLE even for a write`() {
        // Prazos largos: a resolução de DNS de um host inexistente pode levar vários segundos (WSL); o teste ataca o
        // resultado da falha de resolução, não o prazo de leitura.
        connection =
            connectionTo(
                "http://psp-que-nao-existe.invalid/psp/v2",
                connectTimeout = Duration.ofSeconds(30),
                readTimeout = Duration.ofSeconds(30),
            )

        for ((name, operation) in operations) {
            calls.clear()
            withClue(name) {
                failureOf(operation).failure shouldBe ProviderFailure.UNAVAILABLE
                calls.single().outcome shouldBe "UNAVAILABLE"
            }
        }
    }

    @Test
    fun `a base URL that is not http or https is INTERNAL_ERROR and nothing is sent`() {
        for (base in listOf("ftp://localhost:${FakePspTestServer.server.port()}/psp/v2", "file:///etc/psp")) {
            connection = connectionTo(base)
            for ((name, operation) in operations) {
                calls.clear()
                withClue("$base $name") {
                    val e = failureOf(operation)
                    e.failure shouldBe ProviderFailure.INTERNAL_ERROR
                    e.message.orEmpty() shouldNotContain "ftp"
                    e.message.orEmpty() shouldNotContain "file"
                    calls.single().outcome shouldBe "INTERNAL_ERROR"
                }
            }
        }
        FakePspTestServer.requests().shouldBeEmpty()
    }

    @Test
    fun `a response cut at 1 MiB inside the JSON fails closed`() {
        val padding = "x".repeat(OVER_ONE_MIB)
        FakePspTestServer.stubAny(
            200,
            """{"txid":"$txid","status":"ATIVA","valor":{"original":"150.00"},"pad":"$padding"}""",
        )

        failureOf { provider.charge(txid, correlation) }.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `a response above 1 MiB fails closed even when its first MiB is a valid charge`() {
        // O corpo inteiro não é JSON válido (um segundo valor depois de mais de 1 MiB de espaços); só o primeiro MiB é.
        val body =
            """{"txid":"$txid","status":"ATIVA","valor":{"original":"150.00"}}""" +
                " ".repeat(OVER_ONE_MIB) + """{"txid":"outro","status":"CONCLUIDA"}"""
        // Premissa: o leitor do adaptador recusa o corpo inteiro; só o corte em 1 MiB o deixa passar.
        readTree(body.toByteArray()).shouldBeNull()
        FakePspTestServer.stubAny(200, body)

        failureOf { provider.charge(txid, correlation) }.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
    }

    private companion object {
        const val OVER_ONE_MIB = (1 shl 20) + 1024

        fun connectionTo(
            baseUrl: String,
            connectTimeout: Duration = Duration.ofSeconds(2),
            readTimeout: Duration = Duration.ofSeconds(2),
        ) = PaymentProviderConnection(
            environment = PaymentProviderEnvironment.HOMOLOGATION,
            baseUrl = URI.create(baseUrl),
            clientId = FakePspTestServer.CLIENT_ID,
            clientSecret = FakePspTestServer.CLIENT_SECRET,
            connectTimeout = connectTimeout,
            readTimeout = readTimeout,
        )
    }
}
