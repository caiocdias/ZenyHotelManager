package com.zeny.hotel.payments

import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.Optional

/**
 * O registro de integração (`payments.integration_call`) grava como referência remota só um id nos formatos aceitos e
 * nunca um com cara de número de cartão, em qualquer dos formatos (não só no id da order): o que parece um PAN vai
 * `NULL`.
 */
@IntegrationTest
class PaymentIntegrationLogRemoteRefTest(
    @Autowired private val log: PaymentIntegrationLog,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `a remote reference that looks like a card number is never recorded, in any accepted format`() {
        val cases =
            mapOf(
                "txid com um PAN" to ("4111111111111111ABCDEFGHIJ" to null),
                "referência do servidor" to ("abcdefghijklmnopqrstuvwxyzabcdef" to "abcdefghijklmnopqrstuvwxyzabcdef"),
                "txid comum" to ("ABCDEFGHIJKLMNOPQRSTUVWXYZ" to "ABCDEFGHIJKLMNOPQRSTUVWXYZ"),
                "order com um PAN" to ("ORD4111111111111111" to null),
                "order comum" to ("ORD01J9ABCDEFG" to "ORD01J9ABCDEFG"),
            )

        assertSoftly {
            cases.forEach { (name, case) ->
                val (remoteRef, recorded) = case
                withClue(name) { recordedRemoteRef(remoteRef) shouldBe recorded }
            }
        }
    }

    private fun recordedRemoteRef(remoteRef: String): String? {
        val correlation = UuidV7.generate().toString()
        log.record(
            PaymentIntegrationCall(
                PaymentProviderCode("FAKE_PSP"),
                "operation",
                PaymentProviderEnvironment.HOMOLOGATION,
                "SUCCESS",
                200,
                1,
                correlation,
                remoteRef,
            ),
        )
        return jdbc
            .sql("SELECT remote_ref FROM payments.integration_call WHERE correlation_ref = :correlation")
            .param("correlation", correlation)
            .query { rs, _ -> Optional.ofNullable(rs.getString("remote_ref")) }
            .single()
            .orElse(null)
    }
}
