package com.zeny.hotel.payments

import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
 * A migração da venda do Smart POS na transação de cartão (D7 da E18 do M7): as linhas do TEF seguem válidas; o Smart
 * POS exige a origem `PROVIDER`, o id do pagamento no formato (no aprovado) e nenhum NSU; o mesmo pagamento duas vezes
 * no mesmo tipo esbarra no índice único; o TEF não aceita o id do pagamento; a tabela segue *append-only*; e a
 * migração não traz coluna de número de cartão.
 */
@IntegrationTest
class SmartPosCardTransactionMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `a TEF sale and a Smart POS sale from the provider are accepted by both roles`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    insert(
                        client,
                        intent(client),
                        mode = "TEF",
                        source = "CLIENT_REPORT",
                        nsu = nsu(),
                        paymentId = null,
                    ) shouldBe
                        1
                    insert(client, intent(client)) shouldBe 1
                    insert(client, intent(client), outcome = "DISCREPANCY") shouldBe 1
                    insert(
                        client,
                        intent(client),
                        result = "DECLINED",
                        outcome = "DECLINED",
                        paymentId = null,
                    ) shouldBe 1
                }
            }
        }
    }

    @Test
    fun `the mode, the source, the payment id and the NSU must agree`() {
        val rejected =
            mapOf(
                "Smart POS do cliente" to { c: JdbcClient -> insert(c, intent(c), source = "CLIENT_REPORT") },
                "TEF do provedor" to { c: JdbcClient ->
                    insert(c, intent(c), mode = "TEF", source = "PROVIDER", nsu = nsu(), paymentId = null)
                },
                "Smart POS com NSU" to { c: JdbcClient -> insert(c, intent(c), nsu = nsu()) },
                "Smart POS aprovado sem pagamento" to { c: JdbcClient -> insert(c, intent(c), paymentId = null) },
                "TEF com id do pagamento" to { c: JdbcClient ->
                    insert(c, intent(c), mode = "TEF", source = "CLIENT_REPORT", nsu = nsu())
                },
                "pagamento em minúsculas" to { c: JdbcClient -> insert(c, intent(c), paymentId = "pay01") },
                "pagamento com hífen" to { c: JdbcClient -> insert(c, intent(c), paymentId = "PAY-01") },
                "outro modo" to { c: JdbcClient -> insert(c, intent(c), mode = "ECOMMERCE") },
                "outra origem" to { c: JdbcClient -> insert(c, intent(c), source = "WEBHOOK") },
            )

        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") { sqlStateOf { statement(client) } shouldBe CHECK_VIOLATION }
                }
                withClue("$role: pagamento longo demais") {
                    sqlStateOf { insert(client, intent(client), paymentId = "P".repeat(41)) } shouldBe VALUE_TOO_LONG
                }
            }
        }
    }

    @Test
    fun `the same provider payment in the same kind is one transaction only`() {
        val paymentId = paymentId()
        insert(jdbc, intent(jdbc), paymentId = paymentId) shouldBe 1

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    sqlStateOf {
                        insert(
                            client,
                            intent(client),
                            paymentId = paymentId,
                            outcome = "DISCREPANCY",
                        )
                    } shouldBe
                        UNIQUE_VIOLATION
                }
            }
        }
    }

    @Test
    fun `the Smart POS sale is append-only for the owner and for the application role`() {
        val intent = intent(jdbc)
        insert(jdbc, intent)
        val id = idOf(intent)

        listOf(
            "UPDATE payments.card_transaction SET provider_payment_id = 'PAY9' WHERE id = :id",
            "DELETE FROM payments.card_transaction WHERE id = :id",
        ).forEach { sql ->
            withClue("aplicação: $sql") {
                sqlStateOf { jdbc.sql(sql.replace(":id", "'$id'")).update() } shouldBe INSUFFICIENT_PRIVILEGE
            }
            withClue("dono: $sql") {
                sqlStateOf { owner.sql(sql.replace(":id", "'$id'")).update() } shouldBe RESTRICT_VIOLATION
            }
        }
    }

    @Test
    fun `the migration keeps no card number column`() {
        val migration =
            Path.of("src/main/resources/db/migration/payments/V2026_11_27_1400__allow_smart_pos_card_transactions.sql")
        Files.readString(migration).lowercase().let { sql ->
            Regex(
                "\\b(pan|card_number|cvv|cvc|first_digits)\\b",
            ).containsMatchIn(sql.replace(Regex("--.*"), "")) shouldBe
                false
        }
    }

    private fun intent(client: JdbcClient): UUID {
        val id = UuidV7.generate()
        client
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    created_at, version, expires_at)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'FAKE_PSP', 'PENDING',
                    now(), 0, now() + interval '5 minutes')
                """.trimIndent(),
            ).param("id", id)
            .update()
        return id
    }

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos do Smart POS como padrão
    private fun insert(
        client: JdbcClient,
        intent: UUID,
        mode: String = "SMART_POS",
        source: String = "PROVIDER",
        nsu: String? = null,
        paymentId: String? = paymentId(),
        result: String = "APPROVED",
        outcome: String = "RECORDED",
    ): Int =
        client
            .sql(
                """
                INSERT INTO payments.card_transaction (id, intent_id, mode, kind, source, terminal_id, acquirer, nsu,
                    authorization_code, brand, last4, amount, result, outcome, provider_payment_id, reported_at)
                VALUES (:id, :intent, :mode, 'SALE', :source, 'POS-1', 'FAKE_PSP', :nsu, 'AUTH01', 'VISA', '1234',
                    10.00, :result, :outcome, :paymentId, now())
                """.trimIndent(),
            ).param("id", UuidV7.generate())
            .param("intent", intent)
            .param("mode", mode)
            .param("source", source)
            .param("nsu", nsu)
            .param("paymentId", paymentId)
            .param("result", result)
            .param("outcome", outcome)
            .update()

    private fun idOf(intent: UUID): UUID =
        jdbc
            .sql("SELECT id FROM payments.card_transaction WHERE intent_id = :intent LIMIT 1")
            .param("intent", intent)
            .query(UUID::class.java)
            .single()

    private fun nsu(): String = random(NSU_LENGTH)

    private fun paymentId(): String = "PAY" + random(NSU_LENGTH)

    private fun random(length: Int): String = (1..length).map { ('A'..'Z').random() }.joinToString("")

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val NSU_LENGTH = 16
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val RESTRICT_VIOLATION = "23001"
        const val VALUE_TOO_LONG = "22001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
