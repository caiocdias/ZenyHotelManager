package com.zeny.hotel.payments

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
 * A migração do token de cartão (D1 da E20 do M7): `payments.card_token` guarda só o token e o titular cifrados (no
 * formato do `FieldCipher`), a bandeira, os 4 últimos, a validade, o dono, o provedor e o ambiente; os `CHECK`s de
 * formato e de coerência (`ACTIVE` ⇔ cifrados presentes, sem fim e sem quem encerrou); o trigger que recusa mudar o
 * dono, o provedor, o ambiente, a bandeira, os 4 últimos, a validade e a criação e voltar a `ACTIVE`; nenhum `DELETE`
 * (nem pelo dono) e nenhuma coluna de PAN nem de CVV (RNF-10).
 */
@IntegrationTest
class CardTokenMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `an active token and an ended token without ciphertexts are accepted by both roles`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    insert(client) shouldBe 1
                    insert(client, status = "REMOVED", token = null, holder = null, endedAt = true) shouldBe 1
                    insert(client, status = "PURGED", token = null, holder = null, endedAt = true) shouldBe 1
                }
            }
        }
    }

    @Test
    fun `the formats and the coherence of the columns are enforced by the database`() {
        val rejected =
            mapOf(
                "owner type" to { c: JdbcClient -> insert(c, ownerType = "GUEST") },
                "provider lowercase" to { c: JdbcClient -> insert(c, provider = "fake_psp") },
                "environment" to { c: JdbcClient -> insert(c, environment = "TEST") },
                "plain token" to { c: JdbcClient -> insert(c, token = "tok_abcdefgh") },
                "plain holder" to { c: JdbcClient -> insert(c, holder = "MARIA SILVA") },
                "brand with digit" to { c: JdbcClient -> insert(c, brand = "VISA1") },
                "brand lowercase" to { c: JdbcClient -> insert(c, brand = "visa") },
                "last4 with 3 digits" to { c: JdbcClient -> insert(c, last4 = "123") },
                "last4 with letter" to { c: JdbcClient -> insert(c, last4 = "12A4") },
                "month 0" to { c: JdbcClient -> insert(c, month = 0) },
                "month 13" to { c: JdbcClient -> insert(c, month = 13) },
                "year 1999" to { c: JdbcClient -> insert(c, year = 1999) },
                "year 2100" to { c: JdbcClient -> insert(c, year = 2100) },
                "status" to { c: JdbcClient -> insert(c, status = "EXPIRED") },
                "active without token" to { c: JdbcClient -> insert(c, token = null) },
                "active without holder" to { c: JdbcClient -> insert(c, holder = null) },
                "active with end" to { c: JdbcClient -> insert(c, endedAt = true) },
                "active with end actor" to { c: JdbcClient -> insert(c, endedBy = true) },
                "removed with token" to { c: JdbcClient ->
                    insert(c, status = "REMOVED", holder = null, endedAt = true)
                },
                "removed with holder" to { c: JdbcClient ->
                    insert(c, status = "REMOVED", token = null, endedAt = true)
                },
                "purged without end" to { c: JdbcClient -> insert(c, status = "PURGED", token = null, holder = null) },
            )

        assertSoftly {
            roles.forEach { (role, client) ->
                rejected.forEach { (name, statement) ->
                    withClue("$role: $name") { sqlStateOf { statement(client) } shouldBe CHECK_VIOLATION }
                }
            }
        }
    }

    @Test
    fun `an active token ends once, its ciphertexts can be re-encrypted, and an ended one never comes back`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    val id = UuidV7.generate()
                    insert(client, id = id)
                    client.update(id, "token_ciphertext = '$OTHER_CIPHERTEXT'") shouldBe 1
                    client.update(id, ENDED) shouldBe 1
                    sqlStateOf { client.update(id, "status = 'ACTIVE', $CIPHERTEXTS, ended_at = NULL") } shouldBe
                        RESTRICT_VIOLATION
                    sqlStateOf { client.update(id, "status = 'PURGED'") } shouldBe RESTRICT_VIOLATION
                    sqlStateOf { client.update(id, "ended_at = now() + interval '1 day'") } shouldBe RESTRICT_VIOLATION
                }
            }
        }
    }

    @Test
    fun `the owner, the provider, the card data and the creation never change`() {
        val changes =
            listOf(
                "owner_id = gen_random_uuid()",
                "provider = 'OTHER'",
                "environment = 'PRODUCTION'",
                "brand = 'MASTERCARD'",
                "last4 = '9999'",
                "expiry_month = 1",
                "expiry_year = 2098",
                "created_at = now() - interval '1 day'",
                "created_by = gen_random_uuid()",
                "id = gen_random_uuid()",
            )
        assertSoftly {
            roles.forEach { (role, client) ->
                val id = UuidV7.generate()
                insert(client, id = id)
                changes.forEach { change ->
                    withClue("$role: $change") { sqlStateOf { client.update(id, change) } shouldBe RESTRICT_VIOLATION }
                }
            }
        }
    }

    @Test
    fun `no role deletes a token and the application role cannot truncate the table`() {
        val id = UuidV7.generate()
        insert(jdbc, id = id)

        assertSoftly {
            roles.forEach { (role, client) ->
                withClue("$role: delete") {
                    sqlStateOf { client.sql("DELETE FROM payments.card_token WHERE id = '$id'").update() } shouldBe
                        RESTRICT_VIOLATION
                }
            }
            withClue("aplicação: truncate") {
                sqlStateOf { jdbc.sql("TRUNCATE payments.card_token").update() } shouldBe INSUFFICIENT_PRIVILEGE
            }
        }
    }

    @Test
    fun `no column of the table and nothing in the migration keeps a card number or a CVV`() {
        val columns =
            jdbc
                .sql(
                    "SELECT column_name FROM information_schema.columns " +
                        "WHERE table_schema = 'payments' AND table_name = 'card_token'",
                ).query(String::class.java)
                .list()
        columns shouldContain "token_ciphertext"
        columns.forEach { column ->
            withClue(column) {
                column shouldNotContainIgnoringCase "pan"
                column shouldNotContainIgnoringCase "card_number"
                column shouldNotContainIgnoringCase "cvv"
            }
        }
        val migration = Path.of("src/main/resources/db/migration/payments/V2026_11_29_1000__create_card_tokens.sql")
        Files.readString(migration).lowercase().let { sql ->
            Regex("\\b(pan|card_number|cvv|cvc)\\b").containsMatchIn(sql.replace(Regex("--.*"), "")) shouldBe false
        }
    }

    private fun JdbcClient.update(
        id: UUID,
        assignments: String,
    ): Int = sql("UPDATE payments.card_token SET $assignments WHERE id = '$id'").update()

    @Suppress("LongParameterList") // uma coluna por parâmetro, com os valores válidos como padrão
    private fun insert(
        client: JdbcClient,
        id: UUID = UuidV7.generate(),
        ownerType: String = "RESERVATION",
        provider: String = "FAKE_PSP",
        environment: String = "HOMOLOGATION",
        token: String? = CIPHERTEXT,
        holder: String? = CIPHERTEXT,
        brand: String = "VISA",
        last4: String = "1234",
        month: Int = 12,
        year: Int = 2030,
        status: String = "ACTIVE",
        endedAt: Boolean = false,
        endedBy: Boolean = false,
    ): Int =
        client
            .sql(
                """
                INSERT INTO payments.card_token (id, owner_type, owner_id, provider, environment, token_ciphertext,
                    holder_ciphertext, brand, last4, expiry_month, expiry_year, status, created_at, ended_at, ended_by)
                VALUES (:id, :ownerType, gen_random_uuid(), :provider, :environment, :token, :holder, :brand, :last4,
                    :month, :year, :status, now(), CASE WHEN :ended THEN now() END,
                    CASE WHEN :endedBy THEN gen_random_uuid() END)
                """.trimIndent(),
            ).param("id", id)
            .param("ownerType", ownerType)
            .param("provider", provider)
            .param("environment", environment)
            .param("token", token)
            .param("holder", holder)
            .param("brand", brand)
            .param("last4", last4)
            .param("month", month)
            .param("year", year)
            .param("status", status)
            .param("ended", endedAt)
            .param("endedBy", endedBy)
            .update()

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val CIPHERTEXT = "v1:k1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val OTHER_CIPHERTEXT = "v1:k2:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
        const val CIPHERTEXTS = "token_ciphertext = '$CIPHERTEXT', holder_ciphertext = '$CIPHERTEXT'"
        const val ENDED = "status = 'REMOVED', token_ciphertext = NULL, holder_ciphertext = NULL, ended_at = now()"
        const val RESTRICT_VIOLATION = "23001"
        const val CHECK_VIOLATION = "23514"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
