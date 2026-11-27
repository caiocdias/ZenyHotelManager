package com.zeny.hotel.payments

import com.zeny.hotel.shared.AppendOnlyTables
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContainIgnoringCase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID

/**
 * A migração da transação de cartão (D2 da E03 do M7): `payments.card_transaction` é *append-only* (nem o dono muda ou
 * apaga), tem os índices únicos parciais (`(terminal_id, nsu, kind)` e um `RECORDED` por intenção), os `CHECK`s de
 * formato (os do M3: NSU e autorização com até 20 letras e dígitos e no máximo 12 dígitos; bandeira; 4 últimos) e de
 * coerência (aprovado exige NSU e nunca o código de recusa), e nenhuma coluna de PAN nem de CVV (RNF-10).
 */
@IntegrationTest
class CardTransactionMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `a valid approved and a valid declined transaction are accepted by both roles`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    insert(client, intent(client)) shouldBe 1
                    insert(
                        client,
                        intent(client),
                        result = "DECLINED",
                        outcome = "DECLINED",
                        nsu = null,
                        declineCode = "51",
                    ) shouldBe 1
                }
            }
        }
    }

    @Test
    fun `the terminal and NSU are unique per kind and the same NSU in another terminal is another transaction`() {
        val nsu = nsu()
        insert(jdbc, intent(jdbc), terminal = "T1", nsu = nsu)

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf { insert(client, intent(client), terminal = "T1", nsu = nsu) } shouldBe UNIQUE_VIOLATION
                }
            }
        }
        insert(jdbc, intent(jdbc), terminal = "T2", nsu = nsu) shouldBe 1
        // Sem NSU (recusa sem NSU), nenhuma unicidade.
        repeat(2) {
            insert(jdbc, intent(jdbc), result = "DECLINED", outcome = "DECLINED", nsu = null) shouldBe 1
        }
    }

    @Test
    fun `an intent has one RECORDED transaction and any number of the other outcomes`() {
        val intent = intent(jdbc)
        insert(jdbc, intent) shouldBe 1

        roles.forEach { (role, client) ->
            withClue(role) { sqlStateOf { insert(client, intent) } shouldBe UNIQUE_VIOLATION }
        }
        insert(jdbc, intent, outcome = "DISCREPANCY") shouldBe 1
        insert(jdbc, intent, outcome = "DISCREPANCY") shouldBe 1
        insert(jdbc, intent, result = "DECLINED", outcome = "DECLINED", nsu = null) shouldBe 1
    }

    @Test
    fun `the formats and the coherence of the columns are enforced by the database`() {
        val rejected =
            mapOf(
                "mode" to { c: JdbcClient -> insert(c, intent(c), mode = "SMART_POS") },
                "kind" to { c: JdbcClient -> insert(c, intent(c), kind = "REFUND") },
                "source" to { c: JdbcClient -> insert(c, intent(c), source = "PROVIDER") },
                "terminal lowercase" to { c: JdbcClient -> insert(c, intent(c), terminal = "t-01") },
                "terminal with space" to { c: JdbcClient -> insert(c, intent(c), terminal = "T 1") },
                "terminal too long" to { c: JdbcClient -> insert(c, intent(c), terminal = "T".repeat(33)) },
                "acquirer lowercase" to { c: JdbcClient -> insert(c, intent(c), acquirer = "stone") },
                "nsu lowercase" to { c: JdbcClient -> insert(c, intent(c), nsu = "ab12") },
                "nsu too long" to { c: JdbcClient -> insert(c, intent(c), nsu = "A".repeat(21)) },
                "nsu with 13 digits" to { c: JdbcClient -> insert(c, intent(c), nsu = "A1234567890123") },
                "authorization with 13 digits" to { c: JdbcClient ->
                    insert(c, intent(c), authorization = "1234567890123")
                },
                "brand with digit" to { c: JdbcClient -> insert(c, intent(c), brand = "VISA1") },
                "last4 with 3 digits" to { c: JdbcClient -> insert(c, intent(c), last4 = "123") },
                "last4 with letter" to { c: JdbcClient -> insert(c, intent(c), last4 = "12A4") },
                "zero amount" to { c: JdbcClient -> insert(c, intent(c), amount = "0.00") },
                "result" to { c: JdbcClient -> insert(c, intent(c), result = "PENDING") },
                "outcome" to { c: JdbcClient -> insert(c, intent(c), outcome = "UNKNOWN") },
                "approved without NSU" to { c: JdbcClient -> insert(c, intent(c), nsu = null) },
                "approved with decline code" to { c: JdbcClient -> insert(c, intent(c), declineCode = "51") },
                "approved as DECLINED outcome" to { c: JdbcClient -> insert(c, intent(c), outcome = "DECLINED") },
                "declined as RECORDED outcome" to { c: JdbcClient ->
                    insert(c, intent(c), result = "DECLINED", outcome = "RECORDED", nsu = null)
                },
                "decline code lowercase" to { c: JdbcClient ->
                    insert(c, intent(c), result = "DECLINED", outcome = "DECLINED", nsu = null, declineCode = "ab")
                },
                "decline code too long" to { c: JdbcClient ->
                    insert(c, intent(c), result = "DECLINED", outcome = "DECLINED", nsu = null, declineCode = "1234567")
                },
                "unknown intent" to { c: JdbcClient -> insert(c, UuidV7.generate()) },
            )

        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") {
                        sqlStateOf { statement(client) } shouldBe
                            when {
                                name == "unknown intent" -> FOREIGN_KEY_VIOLATION
                                name.endsWith("too long") -> VALUE_TOO_LONG
                                else -> CHECK_VIOLATION
                            }
                    }
                }
            }
        }
    }

    @Test
    fun `terminal and acquirer with 13 or more digits in total, any separator, are refused, up to 12 are accepted`() {
        val long = "1234567890123"
        val withDigits = "T-123456789012"
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue("$role: terminal with 13 digits") {
                    sqlStateOf { insert(client, intent(client), terminal = long) } shouldBe CHECK_VIOLATION
                }
                withClue("$role: terminal with 13 digits inside letters") {
                    sqlStateOf { insert(client, intent(client), terminal = "T${long}X") } shouldBe CHECK_VIOLATION
                }
                withClue("$role: terminal with 19 digits (PAN and CVV)") {
                    sqlStateOf { insert(client, intent(client), terminal = "4111111111111111123") } shouldBe
                        CHECK_VIOLATION
                }
                withClue("$role: acquirer with 13 digits") {
                    sqlStateOf { insert(client, intent(client), acquirer = long) } shouldBe CHECK_VIOLATION
                }
                withClue("$role: acquirer with 19 digits") {
                    sqlStateOf { insert(client, intent(client), acquirer = "4111111111111111123") } shouldBe
                        CHECK_VIOLATION
                }
                withClue("$role: terminal with 12 digits") {
                    insert(client, intent(client), terminal = "123456789012") shouldBe 1
                }
                withClue("$role: terminal with 12 digits and more after a separator") {
                    insert(client, intent(client), terminal = withDigits) shouldBe 1
                }
                withClue("$role: terminal with 22 digits split by a separator") {
                    sqlStateOf { insert(client, intent(client), terminal = "123456789012-1234567890") } shouldBe
                        CHECK_VIOLATION
                }
                withClue("$role: terminal with 13 digits in total split by underscores") {
                    sqlStateOf { insert(client, intent(client), terminal = "4111_1111_1111_1") } shouldBe
                        CHECK_VIOLATION
                }
                withClue("$role: acquirer with 13 digits in total split by underscores") {
                    sqlStateOf { insert(client, intent(client), acquirer = "4111_1111_1111_1") } shouldBe
                        CHECK_VIOLATION
                }
                withClue("$role: terminal with 12 digits in total split by a separator") {
                    insert(client, intent(client), terminal = "123456-123456") shouldBe 1
                }
                withClue("$role: acquirer with 12 digits") {
                    insert(client, intent(client), acquirer = "123456789012") shouldBe 1
                }
            }
        }
    }

    @Test
    fun `transactions are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.card_transaction"
        val intent = intent(jdbc)
        insert(jdbc, intent)
        val id = idOf(intent)

        listOf(
            "UPDATE payments.card_transaction SET brand = 'VISA' WHERE id = :id",
            "DELETE FROM payments.card_transaction WHERE id = :id",
            "TRUNCATE payments.card_transaction",
        ).forEach { sql ->
            withClue(sql) {
                sqlStateOf { jdbc.sql(sql.replace(":id", "'$id'")).update() } shouldBe INSUFFICIENT_PRIVILEGE
            }
        }
        listOf(
            "UPDATE payments.card_transaction SET brand = 'VISA' WHERE id = :id",
            "DELETE FROM payments.card_transaction WHERE id = :id",
        ).forEach { sql ->
            withClue("dono: $sql") {
                sqlStateOf { owner.sql(sql.replace(":id", "'$id'")).update() } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    @Test
    fun `no column of the table and no migration keeps a card number or a CVV`() {
        val columns =
            jdbc
                .sql(
                    "SELECT column_name FROM information_schema.columns " +
                        "WHERE table_schema = 'payments' AND table_name = 'card_transaction'",
                ).query(String::class.java)
                .list()
        columns.shouldContain("nsu")
        columns.forEach { column ->
            withClue(column) {
                column shouldNotContainIgnoringCase "pan"
                column shouldNotContainIgnoringCase "card_number"
                column shouldNotContainIgnoringCase "cvv"
            }
        }
        val migration =
            Path.of("src/main/resources/db/migration/payments/V2026_11_27_1000__create_card_transactions.sql")
        Files.readString(migration).lowercase().let { sql ->
            Regex("\\b(pan|card_number|cvv|cvc)\\b").containsMatchIn(sql.replace(Regex("--.*"), "")) shouldBe false
        }
    }

    private fun intent(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'TEF', 'PENDING',
                    now(), 0, now() + interval '15 minutes')
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun insert(
        client: JdbcClient,
        intent: UUID,
        mode: String = "TEF",
        kind: String = "SALE",
        source: String = "CLIENT_REPORT",
        terminal: String = "T1",
        acquirer: String? = "STONE",
        nsu: String? = nsu(),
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
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer, nsu,
                    authorization_code, brand, last4, amount, result, outcome, decline_code, reported_at)
                VALUES (:id, :intent, :mode, :kind, :source, :terminal, :acquirer, :nsu, :authorization, :brand,
                    :last4, CAST(:amount AS numeric), :result, :outcome, :declineCode, now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("intent", intent)
            .param("mode", mode)
            .param("kind", kind)
            .param("source", source)
            .param("terminal", terminal)
            .param("acquirer", acquirer)
            .param("nsu", nsu)
            .param("authorization", authorization)
            .param("brand", brand)
            .param("last4", last4)
            .param("amount", amount)
            .param("result", result)
            .param("outcome", outcome)
            .param("declineCode", declineCode)
            .update()

    private fun idOf(intent: UUID): UUID =
        jdbc
            .sql("SELECT id FROM payments.card_transaction WHERE intent_id = :intent LIMIT 1")
            .param("intent", intent)
            .query(UUID::class.java)
            .single()

    private fun nsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val NSU_LENGTH = 16
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"

        /** O tamanho da coluna (`VARCHAR(n)`) já recusa o texto longo demais, antes do `CHECK`. */
        const val VALUE_TOO_LONG = "22001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
