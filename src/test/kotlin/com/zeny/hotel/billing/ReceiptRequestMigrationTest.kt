package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID

/**
 * A tabela `billing.receipt_request` (E15 do M7, D1): os `CHECK`s que amarram a situação à confirmação e ao pagamento,
 * a forma e o valor, as chaves estrangeiras (conta, turno e pagamento), a intenção única, os dados que não mudam, as
 * transições da D1 e a linha que nunca é apagada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
class ReceiptRequestMigrationTest(
    @Autowired iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired flyway: Flyway,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val folio = billing.openFolio()
    private val shift =
        billing.openShift(
            asUser(
                iam
                    .createUserWith(
                        TestGrant(BillingTestSupport.definition(BillingPermissions.CASHIER_OPERATE), ALL),
                    ).id.value,
            ),
        )

    @Test
    fun `the status is tied to the confirmation and the payment, and the method and amount are checked`() {
        val intent = UUID.randomUUID()

        insert("AWAITING_PAYMENT", null, null, intentId = intent) shouldBe null
        insert("AWAITING_PAYMENT", null, null, intentId = intent) shouldBe UNIQUE_VIOLATION
        insert("AWAITING_PAYMENT", CONFIRMED, null) shouldBe CHECK_VIOLATION
        insert("UNALLOCATED", null, null) shouldBe CHECK_VIOLATION
        insert("UNALLOCATED", CONFIRMED, null) shouldBe null
        insert("UNALLOCATED", CONFIRMED, UUID.randomUUID()) shouldBe CHECK_VIOLATION
        insert("RECORDED", CONFIRMED, null) shouldBe CHECK_VIOLATION
        insert("OTHER", null, null) shouldBe CHECK_VIOLATION
        insert("AWAITING_PAYMENT", null, null, method = "CASH") shouldBe CHECK_VIOLATION
        insert("AWAITING_PAYMENT", null, null, amount = "0.00") shouldBe CHECK_VIOLATION
        insert("AWAITING_PAYMENT", null, null, amount = "1000000.01") shouldBe CHECK_VIOLATION
        insert("AWAITING_PAYMENT", null, null, amount = "1000000.00") shouldBe null
    }

    @Test
    fun `the folio, the shift and the payment must exist`() {
        insert("RECORDED", CONFIRMED, UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_PAYMENT", null, null, folioId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_PAYMENT", null, null, shiftId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
    }

    @Test
    fun `the request data never changes and only the transitions of the plan are accepted`() {
        val awaiting = insertRow("AWAITING_PAYMENT", null)
        val unallocated = insertRow("UNALLOCATED", CONFIRMED)

        listOf(
            "amount = 1.00",
            "deposit = NOT deposit",
            "requested_by = gen_random_uuid()",
            "payment_intent_id = gen_random_uuid()",
            "folio_id = gen_random_uuid()",
            "requested_shift_id = gen_random_uuid()",
        ).forEach { change ->
            withClue(change) { update(awaiting, change) shouldBe CHECK_VIOLATION }
        }
        update(unallocated, "status = 'AWAITING_PAYMENT', confirmed_at = NULL, version = version + 1") shouldBe
            CHECK_VIOLATION
        update(awaiting, "status = 'UNALLOCATED', confirmed_at = '$CONFIRMED'") shouldBe CHECK_VIOLATION
        update(awaiting, "status = 'UNALLOCATED', confirmed_at = '$CONFIRMED', version = version + 1") shouldBe null
        update(awaiting, "version = version + 1") shouldBe null
        update(awaiting, "version = version") shouldBe CHECK_VIOLATION
        update(awaiting, "version = version - 1") shouldBe CHECK_VIOLATION
        update(awaiting, "confirmed_at = '2026-11-25T10:00:00Z', version = version + 1") shouldBe CHECK_VIOLATION
        update(awaiting, "status = 'AWAITING_PAYMENT', confirmed_at = NULL, version = version + 1") shouldBe
            CHECK_VIOLATION
        sqlStateOf {
            owner
                .sql(
                    "DELETE FROM billing.receipt_request WHERE id = :id",
                ).param("id", awaiting)
                .update()
        } shouldBe
            RESTRICT_VIOLATION
        sqlStateOf {
            jdbc
                .sql(
                    "DELETE FROM billing.receipt_request WHERE id = :id",
                ).param("id", awaiting)
                .update()
        } shouldBe
            RESTRICT_VIOLATION
    }

    @Suppress("LongParameterList") // as colunas variáveis de uma linha de teste
    private fun insert(
        status: String,
        confirmedAt: String?,
        paymentId: UUID?,
        method: String = "PIX",
        amount: String = "10.00",
        intentId: UUID = UUID.randomUUID(),
        folioId: UUID = folio,
        shiftId: UUID = shift,
    ): String? =
        sqlStateOf {
            jdbc
                .sql(
                    "INSERT INTO billing.receipt_request (id, folio_id, method, payment_intent_id, amount, deposit, " +
                        "requested_shift_id, requested_by, requested_at, status, confirmed_at, payment_id, version) " +
                        "VALUES (:id, :folio, :method, :intent, :amount, false, :shift, :by, now(), :status, " +
                        "CAST(:confirmedAt AS timestamptz), :paymentId, 0)",
                ).param("id", UuidV7.generate())
                .param("folio", folioId)
                .param("method", method)
                .param("intent", intentId)
                .param("amount", BigDecimal(amount))
                .param("shift", shiftId)
                .param("by", UuidV7.generate())
                .param("status", status)
                .param("confirmedAt", confirmedAt)
                .param("paymentId", paymentId)
                .update()
        }

    private fun insertRow(
        status: String,
        confirmedAt: String?,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO billing.receipt_request (id, folio_id, method, payment_intent_id, amount, deposit, " +
                    "requested_shift_id, requested_by, requested_at, status, confirmed_at, payment_id, version) " +
                    "VALUES (:id, :folio, 'PIX', :intent, 10.00, false, :shift, :by, now(), :status, " +
                    "CAST(:confirmedAt AS timestamptz), NULL, 0)",
            ).param("id", id)
            .param("folio", folio)
            .param("intent", UUID.randomUUID())
            .param("shift", shift)
            .param("by", UuidV7.generate())
            .param("status", status)
            .param("confirmedAt", confirmedAt)
            .update()
        return id
    }

    private fun update(
        id: UUID,
        set: String,
    ): String? =
        sqlStateOf { jdbc.sql("UPDATE billing.receipt_request SET $set WHERE id = :id").param("id", id).update() }

    private fun sqlStateOf(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: DataAccessException) {
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val CONFIRMED = "2026-11-24T10:00:00Z"
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val RESTRICT_VIOLATION = "23001"
    }
}
