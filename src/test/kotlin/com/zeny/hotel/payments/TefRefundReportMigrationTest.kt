package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.SQLException
import java.sql.Types
import java.util.UUID

/**
 * A migração do reporte do estorno TEF (E25 do M7): `payments.tef_refund_report` *append-only* (nem o dono muda ou
 * apaga), com os `CHECK`s de formato de `payments.card_authorization_report` (o número do cartão não cabe em coluna
 * nenhuma), a FK para `payments.tef_refund` e o índice único `(terminal_id, nsu)`.
 */
@IntegrationTest
class TefRefundReportMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `an approved and a declined report are accepted by both roles`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                val refund = tefRefund(client)
                report(client, refund) shouldBe 1
                val declined =
                    report(client, refund, nsu = null, result = "DECLINED", outcome = "DECLINED", declineCode = "51")
                declined shouldBe 1
                report(client, refund, outcome = "DISCREPANCY") shouldBe 1
            }
        }
    }

    @Test
    fun `the columns hold no card number nor CVV`() {
        jdbc
            .sql(
                "SELECT column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'payments' AND table_name = 'tef_refund_report'",
            ).query(String::class.java)
            .list() shouldContainExactlyInAnyOrder
            listOf(
                "id",
                "refund_id",
                "terminal_id",
                "acquirer",
                "nsu",
                "authorization_code",
                "brand",
                "last4",
                "amount",
                "result",
                "outcome",
                "decline_code",
                "reported_by",
                "reported_at",
            )
    }

    @Test
    fun `the formats, the refund and the unique terminal and NSU are enforced by the database`() {
        val refund = tefRefund(jdbc)
        val nsu = "N${UUID.randomUUID().toString().filter { it.isLetter() }.take(10).uppercase()}"
        report(jdbc, refund, terminal = "T1", nsu = nsu) shouldBe 1

        val rejected =
            mapOf(
                "terminal lowercase" to { c: JdbcClient -> report(c, refund, terminal = "t-01") },
                "terminal as a card number" to { c: JdbcClient -> report(c, refund, terminal = PAN) },
                "acquirer as a card number" to { c: JdbcClient -> report(c, refund, acquirer = "A$PAN") },
                "nsu as a card number" to { c: JdbcClient -> report(c, refund, nsu = PAN) },
                "authorization as a card number" to { c: JdbcClient -> report(c, refund, authorization = PAN) },
                "brand with digit" to { c: JdbcClient -> report(c, refund, brand = "VISA1") },
                "last4 with 3 digits" to { c: JdbcClient -> report(c, refund, last4 = "123") },
                "zero amount" to { c: JdbcClient -> report(c, refund, amount = "0.00") },
                "approved without NSU" to { c: JdbcClient -> report(c, refund, nsu = null) },
                "approved as DECLINED outcome" to { c: JdbcClient -> report(c, refund, outcome = "DECLINED") },
                "declined as RECORDED outcome" to { c: JdbcClient ->
                    report(c, refund, nsu = null, result = "DECLINED", outcome = "RECORDED")
                },
                "unknown outcome" to { c: JdbcClient -> report(c, refund, outcome = "REFUNDED") },
                "refund that is not a TEF refund" to { c: JdbcClient -> report(c, UuidV7.generate()) },
            )
        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") {
                        sqlStateOf { statement(client) } shouldBe
                            if (name == "refund that is not a TEF refund") FOREIGN_KEY_VIOLATION else CHECK_VIOLATION
                    }
                }
                withClue("$role: duplicate") {
                    sqlStateOf { report(client, refund, terminal = "T1", nsu = nsu) } shouldBe UNIQUE_VIOLATION
                }
            }
        }
        // O mesmo NSU em outro terminal é outra operação; recusas sem NSU não se repetem pelo índice.
        report(jdbc, refund, terminal = "T2", nsu = nsu) shouldBe 1
        report(jdbc, refund, nsu = null, result = "DECLINED", outcome = "DECLINED") shouldBe 1
        report(jdbc, refund, nsu = null, result = "DECLINED", outcome = "DECLINED") shouldBe 1
    }

    @Test
    fun `reports are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.tef_refund_report"
        val refund = tefRefund(jdbc)
        report(jdbc, refund)
        val id =
            jdbc
                .sql("SELECT id FROM payments.tef_refund_report WHERE refund_id = :refund")
                .param("refund", refund)
                .query(UUID::class.java)
                .single()
        val statements =
            listOf(
                "UPDATE payments.tef_refund_report SET brand = 'VISA' WHERE id = '$id'",
                "DELETE FROM payments.tef_refund_report WHERE id = '$id'",
            )

        statements.forEach { sql ->
            withClue(sql) { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
            withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
        }
        sqlStateOf { jdbc.sql("TRUNCATE payments.tef_refund_report").update() } shouldBe INSUFFICIENT_PRIVILEGE
    }

    /** Uma devolução de estorno TEF (intenção TEF confirmada, devolução pedida e o prazo), gravada por [client]. */
    private fun tefRefund(client: JdbcClient): UUID {
        val intent = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, succeeded_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'SUCCEEDED', now(),
                    now(), 0, now() + interval '1 hour')
                """.trimIndent(),
            ).param("id", intent)
            .update()
        val refund = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.refund (id, intent_id, amount, reference, status, requested_at, version)
                VALUES (:id, :intent, 10.00, :reference, 'REQUESTED', now(), 0)
                """.trimIndent(),
            ).param("id", refund)
            .param("intent", intent)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        client
            .sql(
                "INSERT INTO payments.tef_refund (refund_id, expires_at, created_at) " +
                    "VALUES (:refund, now() + interval '15 minutes', now())",
            ).param("refund", refund)
            .update()
        return refund
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun report(
        client: JdbcClient,
        refundId: UUID,
        terminal: String = "T-01",
        acquirer: String? = "STONE",
        nsu: String? =
            "N" +
                UUID
                    .randomUUID()
                    .toString()
                    .filter { it.isLetter() }
                    .take(10)
                    .uppercase(),
        authorization: String? = "AUTH01",
        brand: String? = "VISA",
        last4: String? = "1234",
        amount: String = "10.00",
        result: String = "APPROVED",
        outcome: String = "RECORDED",
        declineCode: String? = null,
    ): Int =
        client
            .sql(
                """
                INSERT INTO payments.tef_refund_report (id, refund_id, terminal_id, acquirer, nsu, authorization_code,
                    brand, last4, amount, result, outcome, decline_code, reported_at)
                VALUES (:id, :refund, :terminal, :acquirer, :nsu, :authorization, :brand, :last4, $amount, :result,
                    :outcome, :declineCode, now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("refund", refundId)
            .param("terminal", terminal)
            .param("acquirer", acquirer, Types.VARCHAR)
            .param("nsu", nsu, Types.VARCHAR)
            .param("authorization", authorization, Types.VARCHAR)
            .param("brand", brand, Types.VARCHAR)
            .param("last4", last4, Types.CHAR)
            .param("result", result)
            .param("outcome", outcome)
            .param("declineCode", declineCode, Types.VARCHAR)
            .update()

    private fun sqlStateOf(statement: () -> Unit): String? =
        shouldThrow<DataAccessException> { statement() }.let { e ->
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        /** Um número de cartão de teste (16 dígitos), que nenhuma coluna aceita. */
        const val PAN = "4111111111111111"
        const val CHECK_VIOLATION = "23514"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val UNIQUE_VIOLATION = "23505"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val RESTRICT_VIOLATION = "23001"
    }
}
