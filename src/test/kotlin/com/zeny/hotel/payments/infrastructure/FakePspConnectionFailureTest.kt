package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

/**
 * A leitura da conexão que falha dentro do `FAKE_PSP` (Menor M1 da Task 3 da E01 do M7, D5): a exceção da fonte de
 * conexão nunca escapa crua; vira `PaymentProviderException(INTERNAL_ERROR)` sem causa e sem a mensagem original, nada
 * sai para o provedor, e o log leva só a classe.
 */
@ExtendWith(OutputCaptureExtension::class)
class FakePspConnectionFailureTest {
    private val calls = mutableListOf<PaymentIntegrationCall>()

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

    private val failing = PaymentProviderConnectionSource { throw IllegalStateException("banco fora SEGREDO-991") }
    private val provider = FakePspPaymentProvider(failing, log)
    private val txid = PaymentIdentifiers.newServerReference()
    private val refundId = PaymentIdentifiers.newServerReference()
    private val endToEndId = "E12345678202611211005abcdefghijk"
    private val amount = Money.of(BigDecimal("150.00"))
    private val correlation = "0193f7a2-1111-7000-8000-000000000003"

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

    @Test
    fun `a connection source that throws becomes INTERNAL_ERROR without cause, and nothing goes out`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        for ((name, operation) in operations) {
            withClue(name) {
                val e = shouldThrow<PaymentProviderException> { operation() }
                e.failure shouldBe ProviderFailure.INTERNAL_ERROR
                e.httpStatus.shouldBeNull()
                e.operation shouldBe name
                e.cause.shouldBeNull()
                e.message.orEmpty() shouldNotContain "SEGREDO"
            }
        }
        FakePspTestServer.requests().shouldBeEmpty()
        output.all.substring(start) shouldNotContain "SEGREDO"
    }
}
