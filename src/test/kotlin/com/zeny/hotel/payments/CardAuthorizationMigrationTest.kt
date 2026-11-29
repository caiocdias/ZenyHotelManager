package com.zeny.hotel.payments

import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.SQLException
import java.util.UUID

/**
 * A migração da pré-autorização TEF (E19 do M7): `payments.card_authorization` com os `CHECK`s de situação e de
 * coerência dos valores, e `payments.card_authorization_report` *append-only* (nem o dono muda ou apaga), com os
 * `CHECK`s de formato de `payments.card_transaction` e o índice único `(terminal_id, nsu, kind)`.
 */
@IntegrationTest
class CardAuthorizationMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `a valid authorization and a valid report are accepted by both roles`() {
        roles.forEach { (role, client) ->
            withClue(role) {
                val id = authorization(client)
                report(client, id) shouldBe 1
                report(client, id, kind = "RELEASE") shouldBe 1
            }
        }
    }

    @Test
    fun `the status and the coherence of the values are enforced by the database`() {
        val rejected =
            mapOf(
                "status" to { c: JdbcClient -> authorization(c, status = "OPEN") },
                "mode" to { c: JdbcClient -> authorization(c, mode = "SMART_POS") },
                "zero amount" to { c: JdbcClient -> authorization(c, amount = "0.00") },
                "negative captured" to { c: JdbcClient -> authorization(c, captured = "-1.00") },
                "pending with a captured amount" to { c: JdbcClient -> authorization(c, captured = "1.00") },
                "pending with a valid until" to { c: JdbcClient ->
                    authorization(c, validUntil = "now() + interval '7 days'")
                },
                "authorized without a valid until" to { c: JdbcClient -> authorization(c, status = "AUTHORIZED") },
                "captured above the amount" to { c: JdbcClient ->
                    authorization(c, status = "CAPTURED", validUntil = "now()", captured = "20.00", released = "0.00")
                },
                "captured not adding up" to { c: JdbcClient ->
                    authorization(c, status = "CAPTURED", validUntil = "now()", captured = "4.00", released = "4.00")
                },
                "released without the whole amount" to { c: JdbcClient ->
                    authorization(c, status = "RELEASED", validUntil = "now()", released = "4.00")
                },
            )
        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") { sqlStateOf { statement(client) } shouldBe CHECK_VIOLATION }
                }
            }
        }
        roles.forEach { (_, client) ->
            authorization(client, status = "AUTHORIZED", validUntil = "now() + interval '7 days'")
            authorization(
                client,
                status = "CAPTURED",
                validUntil = "now()",
                captured = "6.00",
                released = "4.00",
            )
            authorization(client, status = "RELEASED", validUntil = "now()", released = "10.00")
        }
    }

    @Test
    fun `the report formats and the unique terminal, NSU and kind are enforced by the database`() {
        val id = authorization(jdbc)
        val nsu = "NSU${UUID.randomUUID().toString().filter { it.isLetter() }.take(8).uppercase()}"
        report(jdbc, id, terminal = "T1", nsu = nsu) shouldBe 1

        val rejected =
            mapOf(
                "kind" to { c: JdbcClient -> report(c, id, kind = "SALE") },
                "terminal lowercase" to { c: JdbcClient -> report(c, id, terminal = "t-01") },
                "terminal with 13 digits" to { c: JdbcClient -> report(c, id, terminal = "1234567890123") },
                "nsu with 13 digits" to { c: JdbcClient -> report(c, id, nsu = "A1234567890123") },
                "brand with digit" to { c: JdbcClient -> report(c, id, brand = "VISA1") },
                "last4 with 3 digits" to { c: JdbcClient -> report(c, id, last4 = "123") },
                "zero amount" to { c: JdbcClient -> report(c, id, amount = "0.00") },
                "approved without NSU" to { c: JdbcClient -> report(c, id, nsu = null) },
                "approved as DECLINED outcome" to { c: JdbcClient -> report(c, id, outcome = "DECLINED") },
                "unknown authorization" to { c: JdbcClient -> report(c, UuidV7.generate()) },
            )
        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") {
                        sqlStateOf { statement(client) } shouldBe
                            if (name == "unknown authorization") FOREIGN_KEY_VIOLATION else CHECK_VIOLATION
                    }
                    withClue("$role: duplicate") {
                        sqlStateOf { report(client, id, terminal = "T1", nsu = nsu) } shouldBe UNIQUE_VIOLATION
                    }
                }
            }
        }
        // O mesmo NSU em outro terminal, ou em outro tipo, é outra transação.
        report(jdbc, id, terminal = "T2", nsu = nsu) shouldBe 1
        report(jdbc, id, terminal = "T1", nsu = nsu, kind = "RELEASE") shouldBe 1
    }

    @Test
    fun `reports are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.card_authorization_report"
        val auth = authorization(jdbc)
        report(jdbc, auth)
        val id =
            jdbc
                .sql("SELECT id FROM payments.card_authorization_report WHERE authorization_id = :a")
                .param("a", auth)
                .query(UUID::class.java)
                .single()
        val statements =
            listOf(
                "UPDATE payments.card_authorization_report SET brand = 'VISA' WHERE id = '$id'",
                "DELETE FROM payments.card_authorization_report WHERE id = '$id'",
            )

        statements.forEach { sql ->
            withClue(sql) { sqlStateOf { jdbc.sql(sql).update() } shouldBe INSUFFICIENT_PRIVILEGE }
            withClue("dono: $sql") { sqlStateOf { owner.sql(sql).update() } shouldBe RESTRICT_VIOLATION }
        }
        sqlStateOf { jdbc.sql("TRUNCATE payments.card_authorization_report").update() } shouldBe INSUFFICIENT_PRIVILEGE
    }

    @Test
    fun `an authorization is never deleted`() {
        val id = authorization(jdbc)

        sqlStateOf { owner.sql("DELETE FROM payments.card_authorization WHERE id = '$id'").update() } shouldBe
            RESTRICT_VIOLATION
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun authorization(
        client: JdbcClient,
        status: String = "PENDING",
        mode: String = "TEF",
        amount: String = "10.00",
        captured: String = "0.00",
        released: String = "0.00",
        validUntil: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        val terminal = if (status in setOf("AUTHORIZED", "CAPTURED", "RELEASED")) "'T-01'" else "NULL"
        val nsu = if (terminal == "NULL") "NULL" else "'NSU1'"
        client
            .sql(
                """
                INSERT INTO payments.card_authorization (id, purpose, target_type, target_id, amount, mode, status,
                    report_expires_at, valid_until, terminal_id, nsu, captured_amount, released_amount, created_at,
                    updated_at, version)
                VALUES (:id, 'test.deposit', 'test.target', gen_random_uuid(), $amount, :mode, :status,
                    now() + interval '15 minutes', ${validUntil ?: "NULL"}, $terminal, $nsu, $captured, $released,
                    now(), now(), 0)
                """.trimIndent(),
            ).param("id", id)
            .param("mode", mode)
            .param("status", status)
            .update()
        return id
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun report(
        client: JdbcClient,
        authorizationId: UUID,
        kind: String = "PRE_AUTHORIZATION",
        terminal: String = "T-01",
        nsu: String? =
            "N" +
                UUID
                    .randomUUID()
                    .toString()
                    .filter { it.isLetter() }
                    .take(10)
                    .uppercase(),
        brand: String? = "VISA",
        last4: String? = "1234",
        amount: String = "10.00",
        outcome: String = "RECORDED",
    ): Int =
        client
            .sql(
                """
                INSERT INTO payments.card_authorization_report (id, authorization_id, kind, terminal_id, acquirer, nsu,
                    authorization_code, brand, last4, amount, result, outcome, reported_at)
                VALUES (:id, :authorization, :kind, :terminal, 'STONE', :nsu, 'AUTH01', :brand, :last4, $amount,
                    'APPROVED', :outcome, now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("authorization", authorizationId)
            .param("kind", kind)
            .param("terminal", terminal)
            .param("nsu", nsu, java.sql.Types.VARCHAR)
            .param("brand", brand, java.sql.Types.VARCHAR)
            .param("last4", last4, java.sql.Types.CHAR)
            .param("outcome", outcome)
            .update()

    private fun sqlStateOf(statement: () -> Unit): String? =
        shouldThrow<DataAccessException> { statement() }.let { e ->
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val CHECK_VIOLATION = "23514"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val UNIQUE_VIOLATION = "23505"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val RESTRICT_VIOLATION = "23001"
    }
}
