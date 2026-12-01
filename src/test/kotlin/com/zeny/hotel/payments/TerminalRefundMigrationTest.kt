package com.zeny.hotel.payments

import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * A migração do estorno Smart POS (E24 do M7): o `CHECK` de `remote_ref` do pedido e do registro de chamadas aceita o
 * id do reembolso da order (e segue recusando o que foge dos formatos), `terminal_operation_state_ck` aceita
 * `REFUNDED` e a divergência de devolução pode vir sem `endToEndId`. Os `CHECK` são só alargados: as linhas existentes
 * seguem valendo sem reescrita (os testes de integração do estorno gravam as linhas novas).
 */
@IntegrationTest
class TerminalRefundMigrationTest(
    @Autowired flyway: Flyway,
) {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)

    private fun definition(name: String): String =
        owner
            .sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = :name")
            .param("name", name)
            .query(String::class.java)
            .single()

    /**
     * Se o valor passa na expressão do `CHECK` [name] (avaliada pelo banco, sem gravar linha), com a coluna
     * `operation` da linha valendo [operation].
     */
    private fun accepts(
        name: String,
        column: String,
        value: String,
        operation: String = "",
    ): Boolean {
        val expression =
            definition(name)
                .removePrefix("CHECK ")
                .replace(column, ":value::text")
                .replace("operation", ":operation::text")
        return owner
            .sql("SELECT COALESCE($expression, TRUE)")
            .param("value", value)
            .param("operation", operation)
            .query(Boolean::class.java)
            .single()
    }

    @Test
    fun `the remote ref accepts the refund id of the order only on the refund and still refuses other formats`() {
        listOf(
            "provider_request_remote_ref_ck" to ("REFUND" to "START_TERMINAL_OPERATION"),
            "integration_call_remote_ref_ck" to ("refundOperation" to "charge"),
        ).forEach { (name, operations) ->
            val (refund, other) = operations
            accepts(name, "remote_ref", "REF01J9REFUND_01-x", refund) shouldBe true
            accepts(name, "remote_ref", "R", refund) shouldBe true
            accepts(name, "remote_ref", "REF with space", refund) shouldBe false
            accepts(name, "remote_ref", "A".repeat(36), refund) shouldBe false
            accepts(name, "remote_ref", "REF01J9REFUND_01-x", other) shouldBe false
            accepts(name, "remote_ref", "abc", other) shouldBe false
        }
    }

    @Test
    fun `the terminal operation state accepts refunded`() {
        definition("terminal_operation_state_ck") shouldContain "'REFUNDED'"
        accepts("terminal_operation_state_ck", "last_state", "REFUNDED") shouldBe true
        accepts("terminal_operation_state_ck", "last_state", "OTHER") shouldBe false
    }

    @Test
    fun `the refund discrepancy may come without endToEndId`() {
        val definition = definition("confirmation_discrepancy_end_to_end_required_ck")
        definition shouldContain "REFUNDED_AFTER_FAILURE"
        definition shouldContain "NOT_DONE_AFTER_SUCCESS"
    }

    @Test
    fun `the migration is applied`() {
        owner
            .sql(
                "SELECT success FROM shared.flyway_schema_history " +
                    "WHERE script LIKE '%V2026_11_30_1100__allow_terminal_refund_requests.sql'",
            ).query(Boolean::class.java)
            .single() shouldBe true
    }
}
