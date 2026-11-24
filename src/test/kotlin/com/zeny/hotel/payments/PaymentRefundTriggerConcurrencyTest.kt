package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource

/**
 * A trava consultiva do trigger `payments.check_refund_insert` por si só (E01 do M7, risco de valor monetário e de
 * concorrência): duas conexões do papel da aplicação, em SQL direto, sem a trava da intenção que a aplicação toma,
 * pedem devoluções da mesma intenção ao mesmo tempo. A segunda espera a primeira terminar e, com a primeira gravada,
 * é recusada; a soma nunca passa do confirmado.
 */
@IntegrationTest
class PaymentRefundTriggerConcurrencyTest(
    @Autowired private val dataSource: DataSource,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `two direct SQL refunds of the same intent are serialized by the trigger and never exceed the confirmed`() {
        val intent = confirmedIntent("100.00")
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { first ->
                first.autoCommit = false
                insertRefund(first, intent, "60.00")

                val second =
                    pool.submit<Unit> {
                        dataSource.connection.use { other ->
                            other.autoCommit = false
                            try {
                                insertRefund(other, intent, "60.00")
                                other.commit()
                            } catch (e: SQLException) {
                                other.rollback()
                                throw e
                            }
                        }
                    }

                // Sem a trava, a segunda não veria a primeira (ainda não confirmada) e gravaria logo.
                shouldThrow<TimeoutException> { second.get(WAIT_MS, TimeUnit.MILLISECONDS) }
                first.commit()

                val failure = shouldThrow<ExecutionException> { second.get(DONE_S, TimeUnit.SECONDS) }
                (failure.cause as SQLException).sqlState shouldBe CHECK_VIOLATION
            }
        } finally {
            pool.shutdownNow()
        }

        refundedSum(intent) shouldBe BigDecimal("60.00")
    }

    @Test
    fun `two direct SQL refunds in repeatable read never exceed the confirmed`() {
        val intent = confirmedIntent("100.00")
        val pool = Executors.newSingleThreadExecutor()
        var secondState: String? = null
        try {
            dataSource.connection.use { first ->
                first.autoCommit = false
                insertRefund(first, intent, "60.00")

                val second =
                    pool.submit<Unit> {
                        dataSource.connection.use { other ->
                            other.autoCommit = false
                            other.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                            try {
                                insertRefund(other, intent, "60.00")
                                other.commit()
                            } catch (e: SQLException) {
                                other.rollback()
                                throw e
                            }
                        }
                    }

                shouldThrow<TimeoutException> { second.get(WAIT_MS, TimeUnit.MILLISECONDS) }
                first.commit()
                secondState =
                    try {
                        second.get(DONE_S, TimeUnit.SECONDS)
                        null
                    } catch (e: ExecutionException) {
                        (e.cause as SQLException).sqlState
                    }
            }
        } finally {
            pool.shutdownNow()
        }

        // Recusada por CHECK ou por falha de serialização; nunca aceita.
        refundedSum(intent) shouldBeLessThanOrEqualTo BigDecimal("100.00")
        (secondState != null) shouldBe true
    }

    private fun confirmedIntent(amount: String): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), :amount, 'MANUAL', 'SUCCEEDED',
                    NULL, now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("amount", BigDecimal(amount))
            .update()
        return id
    }

    private fun insertRefund(
        connection: Connection,
        intent: UUID,
        amount: String,
    ) {
        connection
            .prepareStatement(
                "INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version) " +
                    "VALUES (?, ?, ?, ?, 'REQUESTED', now(), 0)",
            ).use { statement ->
                statement.setObject(1, UuidV7.generate())
                statement.setObject(2, intent)
                statement.setBigDecimal(3, BigDecimal(amount))
                statement.setString(4, PaymentIdentifiers.newServerReference())
                statement.executeUpdate()
            }
    }

    private fun refundedSum(intent: UUID): BigDecimal =
        jdbc
            .sql("SELECT COALESCE(sum(amount), 0) FROM payments.refund WHERE intent_id = :intent")
            .param("intent", intent)
            .query(BigDecimal::class.java)
            .single()

    private companion object {
        const val CHECK_VIOLATION = "23514"
        const val WAIT_MS = 700L
        const val DONE_S = 10L
    }
}
