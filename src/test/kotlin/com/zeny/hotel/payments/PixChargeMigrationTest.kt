package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.PaymentIdentifiers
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
 * As tabelas da cobrança Pix (D2 e D6 da E02 do M7): `payments.pix_charge` guarda o copia-e-cola, *append-only* para o
 * dono (trigger) e para o papel da aplicação (privilégios), com o formato conferido por `CHECK` (até 512 caracteres
 * ASCII imprimíveis); `payments.pix_charge_check` é a cadência da verificação, mutável, sem dado do provedor.
 */
@IntegrationTest
class PixChargeMigrationTest(
    @Autowired flyway: Flyway,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val appendOnly: List<AppendOnlyTables>,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val roles = listOf("dono" to owner, "aplicação" to jdbc)

    @Test
    fun `pix charges are append-only for the owner and for the application role`() {
        appendOnly.flatMap { it.tables() } shouldContain "payments.pix_charge"
        val intent = insertIntent()
        insertCharge(jdbc, intent, COPY) shouldBe 1

        listOf(
            "UPDATE payments.pix_charge SET copy_and_paste = 'outro' WHERE intent_id = :id",
            "DELETE FROM payments.pix_charge WHERE intent_id = :id",
        ).forEach { sql ->
            withClue(sql) {
                sqlStateOf { jdbc.sql(sql).param("id", intent).update() } shouldBe INSUFFICIENT_PRIVILEGE
                sqlStateOf { owner.sql(sql).param("id", intent).update() } shouldBe RESTRICT_VIOLATION
            }
        }
        sqlStateOf { jdbc.sql("TRUNCATE payments.pix_charge").update() } shouldBe INSUFFICIENT_PRIVILEGE
    }

    @Test
    fun `the copy-and-paste is up to 512 printable ASCII characters`() {
        assertSoftly {
            roles.forEach { (role, client) ->
                withClue(role) {
                    listOf(
                        "vazio" to "",
                        "acima de 512" to "A".repeat(MAX + 1),
                        "não ASCII" to "00020126-cópia",
                        "quebra de linha" to "0002\n0126",
                        "tabulação" to "0002\t0126",
                        "DEL" to "0002\u007f0126",
                    ).forEach { (name, value) ->
                        withClue(name) { sqlStateOf { insertCharge(client, insertIntent(), value) } shouldBe CHECK }
                    }
                    insertCharge(client, insertIntent(), " !~" + "A".repeat(MAX - 3)) shouldBe 1
                }
            }
        }
    }

    @Test
    fun `a pix charge belongs to an existing intent and is one per intent`() {
        val intent = insertIntent()
        insertCharge(jdbc, intent, COPY)
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertCharge(client, UuidV7.generate(), COPY) } shouldBe FOREIGN_KEY_VIOLATION
                sqlStateOf { insertCharge(client, intent, COPY) } shouldBe UNIQUE_VIOLATION
            }
        }
    }

    @Test
    fun `the check cadence is mutable by the application, one per intent, with non negative checks`() {
        val intent = insertIntent()
        insertCheck(jdbc, intent, checks = 0) shouldBe 1
        jdbc
            .sql(
                "UPDATE payments.pix_charge_check SET checks = checks + 1, requested_at = now(), " +
                    "next_check_at = now() + interval '1 minute' WHERE intent_id = :id",
            ).param("id", intent)
            .update() shouldBe 1
        roles.forEach { (role, client) ->
            withClue(role) {
                sqlStateOf { insertCheck(client, insertIntent(), checks = -1) } shouldBe CHECK
                sqlStateOf { insertCheck(client, intent, checks = 0) } shouldBe UNIQUE_VIOLATION
                sqlStateOf { insertCheck(client, UuidV7.generate(), checks = 0) } shouldBe FOREIGN_KEY_VIOLATION
            }
        }
    }

    @Test
    fun `one discrepancy per intent, kind and payment, of every kind`() {
        val intent = insertIntent()
        val paid = PaymentIntentFixtures.endToEndId()
        insertDiscrepancy(intent, "PAID_AFTER_EXPIRY", paid) shouldBe 1
        // Outro pagamento na mesma intenção, outro tipo com o mesmo pagamento e outra intenção continuam gravando.
        insertDiscrepancy(intent, "PAID_AFTER_EXPIRY", PaymentIntentFixtures.endToEndId()) shouldBe 1
        insertDiscrepancy(intent, "AMOUNT_MISMATCH", paid) shouldBe 1
        insertDiscrepancy(insertIntent(), "PAID_AFTER_EXPIRY", paid) shouldBe 1

        // A mesma observação de novo, de qualquer tipo (rodada 1 de correção da Task 3).
        sqlStateOf { insertDiscrepancy(intent, "PAID_AFTER_EXPIRY", paid) } shouldBe UNIQUE_VIOLATION
        sqlStateOf { insertDiscrepancy(intent, "AMOUNT_MISMATCH", paid) } shouldBe UNIQUE_VIOLATION
    }

    private fun insertDiscrepancy(
        intent: UUID,
        kind: String,
        endToEndId: String,
    ): Int =
        jdbc
            .sql(
                "INSERT INTO payments.confirmation_discrepancy " +
                    "(id, intent_id, kind, observed_amount, observed_end_to_end_id, observed_at) " +
                    "VALUES (:id, :intent, :kind, 10.00, :endToEndId, now())",
            ).param("id", UuidV7.generate())
            .param("intent", intent)
            .param("kind", kind)
            .param("endToEndId", endToEndId)
            .update()

    private fun insertIntent(): UUID {
        val id = UuidV7.generate()
        owner
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, expires_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 10.00, 'PIX_TEST', 'PENDING',
                    :reference, now(), now() + interval '1 hour', 0)
                """.trimIndent(),
            ).param("id", id)
            .param("reference", PaymentIdentifiers.newServerReference())
            .update()
        return id
    }

    private fun insertCharge(
        client: JdbcClient,
        intent: UUID,
        copyAndPaste: String,
    ): Int =
        client
            .sql(
                "INSERT INTO payments.pix_charge (intent_id, copy_and_paste, created_at) " +
                    "VALUES (:intent, :copy, now())",
            ).param("intent", intent)
            .param("copy", copyAndPaste)
            .update()

    private fun insertCheck(
        client: JdbcClient,
        intent: UUID,
        checks: Int,
    ): Int =
        client
            .sql(
                "INSERT INTO payments.pix_charge_check (intent_id, next_check_at, checks, requested_at) " +
                    "VALUES (:intent, now(), :checks, NULL)",
            ).param("intent", intent)
            .param("checks", checks)
            .update()

    private fun sqlStateOf(statement: () -> Unit): String? =
        (shouldThrow<DataAccessException> { statement() }.mostSpecificCause as SQLException).sqlState

    private companion object {
        const val MAX = 512
        const val COPY = "00020126580014BR.GOV.BCB.PIX0136copia-e-cola-de-teste"
        const val CHECK = "23514"
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
