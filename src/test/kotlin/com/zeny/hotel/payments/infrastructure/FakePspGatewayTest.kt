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
import com.zeny.hotel.payments.application.PixChargeState
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderObservation
import com.zeny.hotel.payments.application.ProviderObservations
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * O adaptador `FAKE_PSP` contra o PSP de mentira (WireMock), sem Spring (D5, D8 e D9 da E01 do M7): o caminho, o
 * método, o `Authorization`, o corpo, a conversão da resposta, a classificação de cada falha e o registro de cada
 * chamada. Toda resposta ambígua ou incompleta falha fechado (`UNKNOWN_OUTCOME`).
 */
class FakePspGatewayTest {
    private val mapper = JsonMapper.builder().build()
    private val calls = mutableListOf<PaymentIntegrationCall>()
    private var connection: PaymentProviderConnection? = connectionTo(FakePspTestServer.baseUrl)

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
    private val returnId = "D12345678202611211100abcdefghijk"
    private val amount = Money.of(BigDecimal("150.00"))
    private val correlation = "0193f7a2-1111-7000-8000-000000000001"

    private fun newCharge() = NewPixCharge(txid, amount, Duration.ofHours(1), correlation)

    private fun newRefund() = NewProviderRefund(endToEndId, refundId, amount, correlation)

    /** As quatro chamadas diretas, cada uma com o método HTTP que usa. */
    private val operations: List<Triple<String, Boolean, () -> Any>> =
        listOf(
            Triple("createCharge", true) { provider.createCharge(newCharge()) },
            Triple("charge", false) { provider.charge(txid, correlation) },
            Triple("refund", true) { provider.refund(newRefund()) },
            Triple("refundStatus", false) { provider.refundStatus(endToEndId, refundId, correlation) },
        )

    companion object {
        private fun connectionTo(
            baseUrl: String,
            readTimeout: Duration = Duration.ofSeconds(10),
        ) = PaymentProviderConnection(
            environment = PaymentProviderEnvironment.HOMOLOGATION,
            baseUrl = URI.create(baseUrl),
            clientId = FakePspTestServer.CLIENT_ID,
            clientSecret = FakePspTestServer.CLIENT_SECRET,
            connectTimeout = Duration.ofSeconds(2),
            readTimeout = readTimeout,
        )

        /** A primeira chamada da JVM carrega o cliente HTTP e passaria dos 100 ms do timeout curto: aquece antes. */
        @JvmStatic
        @BeforeAll
        fun warmUp() {
            FakePspTestServer.reset()
            FakePspTestServer.stubAny(404, "{}")
            val warm =
                FakePspPaymentProvider(
                    { connectionTo(FakePspTestServer.baseUrl, Duration.ofMillis(100)) },
                    object : PaymentIntegrationLog {
                        override fun record(call: PaymentIntegrationCall) = Unit

                        override fun lastSuccessAt(
                            code: PaymentProviderCode,
                            environment: PaymentProviderEnvironment,
                        ): Instant? = null

                        override fun lastFailure(
                            code: PaymentProviderCode,
                            environment: PaymentProviderEnvironment,
                        ): PaymentProviderLastFailure? = null
                    },
                )
            repeat(3) {
                runCatching { warm.charge(PaymentIdentifiers.newServerReference(), "warm") }
                runCatching {
                    warm.createCharge(
                        NewPixCharge(
                            PaymentIdentifiers.newServerReference(),
                            Money.of(BigDecimal.ONE),
                            Duration.ofHours(1),
                            "warm",
                        ),
                    )
                }
            }
            FakePspTestServer.reset()
        }
    }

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
    fun `the code is FAKE_PSP and it never allows production`() {
        provider.code shouldBe PaymentProviderCode("FAKE_PSP")
        provider.allowsProduction shouldBe false
    }

    @Test
    fun `createCharge sends PUT cob with the bearer, the amount and the expiry, and returns the active charge`() {
        FakePspTestServer.stubCreateCharge(txid, "150.00")

        val charge = provider.createCharge(newCharge())

        charge.txid shouldBe txid
        charge.state shouldBe PixChargeState.ACTIVE
        charge.amount shouldBe amount
        charge.copyAndPaste shouldBe "00020126-copia-e-cola"
        charge.payment.shouldBeNull()
        val request = FakePspTestServer.requests().single()
        request.method.value() shouldBe "PUT"
        request.url shouldBe "${FakePspTestServer.BASE_PATH}/cob/$txid"
        request.getHeader("Authorization") shouldBe FakePspTestServer.bearer
        val body = mapper.readTree(request.bodyAsString)
        body["valor"]["original"].asString() shouldBe "150.00"
        body["calendario"]["expiracao"].asLong() shouldBe 3600
        val call = calls.single()
        call.provider shouldBe PaymentProviderCode("FAKE_PSP")
        call.operation shouldBe "createCharge"
        call.outcome shouldBe "SUCCESS"
        call.httpStatus shouldBe 201
        call.environment shouldBe PaymentProviderEnvironment.HOMOLOGATION
        call.correlationRef shouldBe correlation
        call.remoteRef shouldBe txid
    }

    @Test
    fun `a paid charge becomes Paid with the validated endToEndId`() {
        val paid = FakePspTestServer.payment(endToEndId, txid, "150.00")
        FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "CONCLUIDA", "150.00", "[$paid]"))

        val charge = provider.charge(txid, correlation)

        charge.state shouldBe PixChargeState.COMPLETED
        val payment = charge.payment.shouldNotBeNull()
        payment.endToEndId shouldBe endToEndId
        payment.amount shouldBe amount
        payment.paidAt shouldBe Instant.parse("2026-11-21T10:05:00.123Z")
        ProviderObservations.fromCharge(charge) shouldBe
            ProviderObservation.Paid(amount, Instant.parse("2026-11-21T10:05:00.123Z"), endToEndId)
        FakePspTestServer
            .requests()
            .single()
            .method
            .value() shouldBe "GET"
        calls.single().remoteRef shouldBe txid
        calls.single().operation shouldBe "charge"
    }

    @Test
    fun `an active charge is still pending and a removed one fails with a stable code`() {
        FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "ATIVA", "150.00"))
        ProviderObservations.fromCharge(provider.charge(txid, correlation)) shouldBe ProviderObservation.StillPending

        FakePspTestServer.reset()
        FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "REMOVIDA_PELO_PSP", "150.00"))
        ProviderObservations.fromCharge(provider.charge(txid, correlation)) shouldBe
            ProviderObservation.Failed("CHARGE_REMOVED_BY_PROVIDER")

        FakePspTestServer.reset()
        FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "REMOVIDA_PELO_USUARIO_RECEBEDOR", "150.00"))
        ProviderObservations.fromCharge(provider.charge(txid, correlation)) shouldBe
            ProviderObservation.Failed("CHARGE_REMOVED_BY_RECEIVER")
    }

    @Test
    fun `refund sends PUT devolucao with the amount and refundStatus reads it back`() {
        FakePspTestServer.stubRefund(
            endToEndId,
            refundId,
            FakePspTestServer.refund(refundId, returnId, "150.00", "EM_PROCESSAMENTO"),
        )
        FakePspTestServer.stubRefundStatus(
            endToEndId,
            refundId,
            FakePspTestServer.refund(refundId, returnId, "150.00", "DEVOLVIDO"),
        )

        val requested = provider.refund(newRefund())
        val settled = provider.refundStatus(endToEndId, refundId, correlation)

        requested.refundId shouldBe refundId
        requested.returnId shouldBe returnId
        requested.state shouldBe ProviderRefundState.PROCESSING
        requested.amount shouldBe amount
        settled.state shouldBe ProviderRefundState.REFUNDED
        val put = FakePspTestServer.requests().first { it.method.value() == "PUT" }
        put.url shouldBe "${FakePspTestServer.BASE_PATH}/pix/$endToEndId/devolucao/$refundId"
        put.getHeader("Authorization") shouldBe FakePspTestServer.bearer
        mapper.readTree(put.bodyAsString)["valor"].asString() shouldBe "150.00"
        calls.map { it.operation } shouldBe listOf("refund", "refundStatus")
        calls.map { it.remoteRef } shouldBe listOf(returnId, returnId)
    }

    @Test
    fun `each HTTP error status of each call maps to the D5 failure, permanent or temporary`() {
        val expected =
            mapOf(
                400 to ProviderFailure.VALIDATION,
                401 to ProviderFailure.UNAUTHORIZED,
                403 to ProviderFailure.FORBIDDEN,
                404 to ProviderFailure.NOT_FOUND,
                422 to ProviderFailure.VALIDATION,
                429 to ProviderFailure.SERVER_ERROR,
                302 to ProviderFailure.SERVER_ERROR,
                500 to ProviderFailure.SERVER_ERROR,
                503 to ProviderFailure.SERVER_ERROR,
            )
        for ((name, _, operation) in operations) {
            for ((status, failure) in expected) {
                FakePspTestServer.reset()
                calls.clear()
                FakePspTestServer.stubAny(status, """{"title":"erro","status":$status}""")

                val e = failureOf(operation)

                withClue("$name $status") {
                    e.failure shouldBe failure
                    e.httpStatus shouldBe status
                    calls.single().outcome shouldBe failure.name
                    calls.single().httpStatus shouldBe status
                    calls.single().operation shouldBe name
                }
            }
        }
        ProviderFailure.VALIDATION.temporary shouldBe false
        ProviderFailure.UNAUTHORIZED.temporary shouldBe false
        ProviderFailure.FORBIDDEN.temporary shouldBe false
        ProviderFailure.NOT_FOUND.temporary shouldBe false
        ProviderFailure.NOT_CONFIGURED.temporary shouldBe false
        ProviderFailure.SERVER_ERROR.temporary shouldBe true
        ProviderFailure.UNAVAILABLE.temporary shouldBe true
        ProviderFailure.UNKNOWN_OUTCOME.temporary shouldBe true
        ProviderFailure.INTERNAL_ERROR.temporary shouldBe true
    }

    @Test
    fun `a refused connection is UNAVAILABLE for reads and writes`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        connection = connectionTo("http://localhost:$closedPort/psp/v2")

        for ((name, _, operation) in operations) {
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
    fun `a read timeout is UNKNOWN_OUTCOME on a PUT and UNAVAILABLE on a GET`() {
        connection = connectionTo(FakePspTestServer.baseUrl, Duration.ofMillis(100))
        FakePspTestServer.stubAny(201, FakePspTestServer.charge(txid, "ATIVA", "150.00"), delayMs = 400)

        for ((name, write, operation) in operations) {
            calls.clear()
            withClue(name) {
                val e = failureOf(operation)
                e.failure shouldBe if (write) ProviderFailure.UNKNOWN_OUTCOME else ProviderFailure.UNAVAILABLE
                calls.single().outcome shouldBe e.failure.name
            }
        }
    }

    @Test
    fun `a charge response without the expected field or with another txid is UNKNOWN_OUTCOME`() {
        val bodies =
            listOf(
                """{"status":"ATIVA","valor":{"original":"150.00"}}""",
                FakePspTestServer.charge(PaymentIdentifiers.newServerReference(), "ATIVA", "150.00"),
                FakePspTestServer.charge(txid, "ATIVA", "149.99"),
                FakePspTestServer.charge(txid, "STATUS_NOVO", "150.00"),
                FakePspTestServer.charge(txid, "ATIVA", "abc"),
                "não é JSON",
                "",
            )
        for (body in bodies) {
            FakePspTestServer.reset()
            calls.clear()
            FakePspTestServer.stubCreateCharge(txid, "150.00", body)

            withClue(body) {
                val e = failureOf { provider.createCharge(newCharge()) }
                e.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
                calls.single().outcome shouldBe "UNKNOWN_OUTCOME"
                calls.single().httpStatus shouldBe 201
            }
        }
    }

    @Test
    fun `a paid charge with two payments, none, or an endToEndId out of the pattern fails closed`() {
        val good = FakePspTestServer.payment(endToEndId, txid, "150.00")
        val other = FakePspTestServer.payment("E12345678202611211006zzzzzzzzzzz", txid, "150.00")
        val bodies =
            listOf(
                FakePspTestServer.charge(txid, "CONCLUIDA", "150.00", "[$good,$other]"),
                FakePspTestServer.charge(txid, "CONCLUIDA", "150.00", "[]"),
                FakePspTestServer.charge(txid, "CONCLUIDA", "150.00"),
                FakePspTestServer.charge(txid, "ATIVA", "150.00", "[$good]"),
                FakePspTestServer.charge(
                    txid,
                    "CONCLUIDA",
                    "150.00",
                    "[${FakePspTestServer.payment("E1234567820261121100", txid, "150.00")}]",
                ),
                FakePspTestServer.charge(
                    txid,
                    "CONCLUIDA",
                    "150.00",
                    "[${FakePspTestServer.payment("X12345678202611211005abcdefghijk", txid, "150.00")}]",
                ),
                FakePspTestServer.charge(
                    txid,
                    "CONCLUIDA",
                    "150.00",
                    "[${FakePspTestServer.payment(endToEndId, PaymentIdentifiers.newServerReference(), "150.00")}]",
                ),
                FakePspTestServer.charge(
                    txid,
                    "CONCLUIDA",
                    "150.00",
                    "[${FakePspTestServer.payment(endToEndId, txid, "150.00", at = "ontem")}]",
                ),
            )
        for (body in bodies) {
            FakePspTestServer.reset()
            calls.clear()
            FakePspTestServer.stubCharge(txid, body)

            withClue(body) {
                failureOf { provider.charge(txid, correlation) }.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
                calls.single().outcome shouldBe "UNKNOWN_OUTCOME"
            }
        }
    }

    @Test
    fun `a refund response with another id, without rtrId, with another amount or an unknown status fails closed`() {
        val bodies =
            listOf(
                FakePspTestServer.refund(
                    PaymentIdentifiers.newServerReference(),
                    returnId,
                    "150.00",
                    "EM_PROCESSAMENTO",
                ),
                """{"id":"$refundId","valor":"150.00","status":"EM_PROCESSAMENTO"}""",
                FakePspTestServer.refund(refundId, "D123", "150.00", "EM_PROCESSAMENTO"),
                FakePspTestServer.refund(refundId, returnId, "10.00", "EM_PROCESSAMENTO"),
                FakePspTestServer.refund(refundId, returnId, "150.00", "OUTRO"),
            )
        for (body in bodies) {
            FakePspTestServer.reset()
            calls.clear()
            FakePspTestServer.stubRefund(endToEndId, refundId, body)

            withClue(body) {
                failureOf { provider.refund(newRefund()) }.failure shouldBe ProviderFailure.UNKNOWN_OUTCOME
            }
        }
        FakePspTestServer.reset()
        FakePspTestServer.stubRefundStatus(endToEndId, refundId, """{"id":"$refundId","status":"DEVOLVIDO"}""")
        failureOf { provider.refundStatus(endToEndId, refundId, correlation) }.failure shouldBe
            ProviderFailure.UNKNOWN_OUTCOME
    }

    @Test
    fun `without connection the call is NOT_CONFIGURED, nothing is sent and nothing is recorded`() {
        connection = null

        for ((name, _, operation) in operations) {
            withClue(name) { failureOf(operation).failure shouldBe ProviderFailure.NOT_CONFIGURED }
        }
        FakePspTestServer.requests().shouldBeEmpty()
        calls.shouldBeEmpty()
    }

    @Test
    fun `the provider message goes sanitized to the exception, without credential, digits or e-mail`() {
        FakePspTestServer.stubAny(
            400,
            """{"title":"Cobrança inválida","status":400,"detail":"cliente ${FakePspTestServer.CLIENT_ID} com """ +
                """segredo ${FakePspTestServer.CLIENT_SECRET}, contato maria@example.com, CPF 52998224725"}""",
        )

        val e = failureOf { provider.createCharge(newCharge()) }

        val message = e.sanitizedMessage.shouldNotBeNull()
        message shouldContain "***"
        for (text in listOf(message, e.message.orEmpty())) {
            text shouldNotContain FakePspTestServer.CLIENT_ID
            text shouldNotContain FakePspTestServer.CLIENT_SECRET
            text shouldNotContain "maria@example.com"
            text shouldNotContain "52998224725"
        }
        calls shouldHaveSize 1
    }
}
