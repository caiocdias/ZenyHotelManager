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
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.SQLException
import java.util.UUID

/**
 * A tabela `billing.refund_request` (E17 do M7, D1): os `CHECK`s que amarram a situação à resolução, ao código da
 * recusa e à linha de reembolso, a forma, o valor, o motivo e a aprovação; as chaves estrangeiras (conta, recebimento,
 * turno e linha de reembolso); a devolução única; os dados que não mudam; as transições da D1 e a linha que nunca é
 * apagada. A lista do `CHECK` de `status` é a de [RefundRequestState].
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LargeClass", "TooManyFunctions") // um cenário por regra da tabela
class RefundRequestMigrationTest(
    @Autowired iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired flyway: Flyway,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val cashier =
        asUser(
            iam
                .createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.CASHIER_OPERATE), ALL),
                    TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
                ).id.value,
        )
    private val shift = billing.openShift(cashier)
    private val folio = billing.openFolio()
    private val payment = cashPayment(folio)

    @Test
    fun `the status is tied to the resolution, the failure code and the refund line`() {
        val line = cashPayment(folio)

        insert("AWAITING_REFUND", null, null, null) shouldBe null
        insert("AWAITING_REFUND", SETTLED, null, null) shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, "PROVIDER_REFUSED", null) shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, line) shouldBe CHECK_VIOLATION
        insert("UNALLOCATED", null, null, null) shouldBe CHECK_VIOLATION
        insert("UNALLOCATED", SETTLED, null, null) shouldBe null
        insert("UNALLOCATED", SETTLED, "PROVIDER_REFUSED", null) shouldBe CHECK_VIOLATION
        insert("UNALLOCATED", SETTLED, null, line) shouldBe CHECK_VIOLATION
        insert("RECORDED", SETTLED, null, null) shouldBe CHECK_VIOLATION
        insert("RECORDED", null, null, line) shouldBe CHECK_VIOLATION
        insert("RECORDED", SETTLED, "PROVIDER_REFUSED", line) shouldBe CHECK_VIOLATION
        insert("RECORDED", SETTLED, null, line) shouldBe null
        insert("FAILED", SETTLED, null, null) shouldBe CHECK_VIOLATION
        insert("FAILED", null, "PROVIDER_REFUSED", null) shouldBe CHECK_VIOLATION
        insert("FAILED", SETTLED, "PROVIDER_REFUSED", line) shouldBe CHECK_VIOLATION
        insert("FAILED", SETTLED, "PROVIDER_REFUSED", null) shouldBe null
        insert("OTHER", null, null, null) shouldBe CHECK_VIOLATION
    }

    @Test
    fun `the status list of the check is the list of RefundRequestState`() {
        val definition =
            owner
                .sql(
                    "SELECT pg_get_constraintdef(oid) FROM pg_constraint " +
                        "WHERE conname = 'refund_request_status_ck' AND conrelid = 'billing.refund_request'::regclass",
                ).query(String::class.java)
                .single()

        Regex("status\\)::text = '([A-Z_]+)'::text")
            .findAll(definition)
            .map { it.groupValues[1] }
            .toSet()
            .toList() shouldContainExactlyInAnyOrder RefundRequestState.entries.map { it.name }
    }

    @Test
    fun `the method, the amount, the reason, the failure code and the approval are checked`() {
        insert("AWAITING_REFUND", null, null, null, method = "CASH") shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, amount = "0.00") shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, amount = "1000000.01") shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, amount = "1000000.00") shouldBe null
        insert("AWAITING_REFUND", null, null, null, reason = "") shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, reason = " com espaço ") shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, reason = "x".repeat(201)) shouldBe VALUE_TOO_LONG
        insert("AWAITING_REFUND", null, null, null, reason = "x".repeat(200)) shouldBe null
        insert("FAILED", SETTLED, "minúsculo", null) shouldBe CHECK_VIOLATION
        insert("FAILED", SETTLED, "A".repeat(41), null) shouldBe VALUE_TOO_LONG
        insert("FAILED", SETTLED, "A".repeat(40), null) shouldBe null
        insert("AWAITING_REFUND", null, null, null, approvalId = UUID.randomUUID()) shouldBe CHECK_VIOLATION
        insert("AWAITING_REFUND", null, null, null, approvedBy = UUID.randomUUID()) shouldBe CHECK_VIOLATION
        insert(
            "AWAITING_REFUND",
            null,
            null,
            null,
            approvalId = UUID.randomUUID(),
            approvedBy = UUID.randomUUID(),
        ) shouldBe null
    }

    @Test
    fun `the folio, the payment, the shift and the refund line must exist, and the refund is unique`() {
        val refund = UUID.randomUUID()
        val foreign = cashPayment(billing.openFolio())

        insert("AWAITING_REFUND", null, null, null, folioId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_REFUND", null, null, null, paymentId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_REFUND", null, null, null, paymentId = foreign) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_REFUND", null, null, null, shiftId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("RECORDED", SETTLED, null, UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
        insert("RECORDED", SETTLED, null, foreign) shouldBe FOREIGN_KEY_VIOLATION
        insert("AWAITING_REFUND", null, null, null, refundId = refund) shouldBe null
        insert("AWAITING_REFUND", null, null, null, refundId = refund) shouldBe UNIQUE_VIOLATION
    }

    @Test
    fun `the request data never changes and only the transitions of the plan are accepted`() {
        val line = cashPayment(folio)
        val awaiting = insertRow("AWAITING_REFUND", null)
        val unallocated = insertRow("UNALLOCATED", SETTLED)
        val failed = insertRow("FAILED", SETTLED, "PROVIDER_REFUSED")

        listOf(
            "amount = 1.00",
            "deposit = NOT deposit",
            "reason = 'outro motivo'",
            "requested_by = gen_random_uuid()",
            "refund_id = gen_random_uuid()",
            "payment_id = gen_random_uuid()",
            "folio_id = gen_random_uuid()",
            "requested_shift_id = gen_random_uuid()",
            "approval_id = gen_random_uuid(), approved_by = gen_random_uuid()",
        ).forEach { change ->
            withClue(change) { update(awaiting, "$change, version = version + 1") shouldBe CHECK_VIOLATION }
        }
        update(awaiting, "status = 'UNALLOCATED', settled_at = '$SETTLED'") shouldBe CHECK_VIOLATION
        update(awaiting, "status = 'UNALLOCATED', settled_at = '$SETTLED', version = version + 1") shouldBe null
        update(unallocated, "status = 'AWAITING_REFUND', settled_at = NULL, version = version + 1") shouldBe
            CHECK_VIOLATION
        update(unallocated, "status = 'FAILED', failure_code = 'X', version = version + 1") shouldBe CHECK_VIOLATION
        update(unallocated, "settled_at = '2026-11-25T10:00:00Z', version = version + 1") shouldBe CHECK_VIOLATION
        update(
            unallocated,
            "status = 'RECORDED', refund_payment_id = '$line', version = version + 1",
        ) shouldBe null
        update(unallocated, "status = 'UNALLOCATED', refund_payment_id = NULL, version = version + 1") shouldBe
            CHECK_VIOLATION
        update(failed, "status = 'RECORDED', refund_payment_id = '$line', version = version + 1") shouldBe
            CHECK_VIOLATION
        update(failed, "failure_code = 'OTHER_CODE', version = version + 1") shouldBe CHECK_VIOLATION
        update(failed, "version = version") shouldBe CHECK_VIOLATION
        update(failed, "version = version - 1") shouldBe CHECK_VIOLATION
        update(failed, "version = version + 1") shouldBe null
    }

    @Test
    fun `a failed refund request frees the amount but the row is never deleted`() {
        val awaiting = insertRow("AWAITING_REFUND", null)

        update(
            awaiting,
            "status = 'FAILED', settled_at = '$SETTLED', failure_code = 'X', version = version + 1",
        ) shouldBe
            null
        listOf(owner, jdbc).forEach { client ->
            sqlStateOf {
                client.sql("DELETE FROM billing.refund_request WHERE id = :id").param("id", awaiting).update()
            } shouldBe RESTRICT_VIOLATION
        }
    }

    private fun cashPayment(folioId: UUID): UUID =
        UUID.fromString(
            billing
                .call(
                    POST,
                    "/api/v1/folios/$folioId/payments",
                    cashier,
                    mapOf("method" to "CASH", "amount" to "10.00"),
                ).let { with(billing) { it.expect(201)["id"].asString() } },
        )

    @Suppress("LongParameterList") // as colunas variáveis de uma linha de teste
    private fun insert(
        status: String,
        settledAt: String?,
        failureCode: String?,
        refundPaymentId: UUID?,
        method: String = "PIX",
        amount: String = "10.00",
        reason: String = "Motivo",
        refundId: UUID = UUID.randomUUID(),
        folioId: UUID = folio,
        paymentId: UUID = payment,
        shiftId: UUID = shift,
        approvalId: UUID? = null,
        approvedBy: UUID? = null,
    ): String? =
        sqlStateOf {
            jdbc
                .sql(
                    "INSERT INTO billing.refund_request (id, folio_id, payment_id, method, deposit, amount, reason, " +
                        "refund_id, requested_shift_id, requested_by, requested_at, approval_id, approved_by, " +
                        "status, settled_at, failure_code, refund_payment_id, version) " +
                        "VALUES (:id, :folio, :payment, :method, false, :amount, :reason, :refund, :shift, :by, " +
                        "now(), :approvalId, :approvedBy, :status, CAST(:settledAt AS timestamptz), :failureCode, " +
                        ":refundPaymentId, 0)",
                ).param("id", UuidV7.generate())
                .param("folio", folioId)
                .param("payment", paymentId)
                .param("method", method)
                .param("amount", BigDecimal(amount))
                .param("reason", reason)
                .param("refund", refundId)
                .param("shift", shiftId)
                .param("by", UuidV7.generate())
                .param("approvalId", approvalId)
                .param("approvedBy", approvedBy)
                .param("status", status)
                .param("settledAt", settledAt)
                .param("failureCode", failureCode)
                .param("refundPaymentId", refundPaymentId)
                .update()
        }

    private fun insertRow(
        status: String,
        settledAt: String?,
        failureCode: String? = null,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO billing.refund_request (id, folio_id, payment_id, method, deposit, amount, reason, " +
                    "refund_id, requested_shift_id, requested_by, requested_at, status, settled_at, failure_code, " +
                    "version) VALUES (:id, :folio, :payment, 'PIX', false, 10.00, 'Motivo', gen_random_uuid(), " +
                    ":shift, :by, now(), :status, CAST(:settledAt AS timestamptz), :failureCode, 0)",
            ).param("id", id)
            .param("folio", folio)
            .param("payment", payment)
            .param("shift", shift)
            .param("by", UuidV7.generate())
            .param("status", status)
            .param("settledAt", settledAt)
            .param("failureCode", failureCode)
            .update()
        return id
    }

    private fun update(
        id: UUID,
        set: String,
    ): String? =
        sqlStateOf { jdbc.sql("UPDATE billing.refund_request SET $set WHERE id = :id").param("id", id).update() }

    private fun sqlStateOf(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: DataAccessException) {
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val SETTLED = "2026-11-26T10:00:00Z"
        const val CHECK_VIOLATION = "23514"
        const val VALUE_TOO_LONG = "22001"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val RESTRICT_VIOLATION = "23001"
    }
}
