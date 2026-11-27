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
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.sql.SQLException
import java.util.UUID

/**
 * Ataques do testador de etapa à tabela `billing.receipt_request` (E15 do M7, D1) com pagamentos reais (lacunas das
 * revisões da Task 1): `UNALLOCATED → RECORDED` que reescreve `confirmed_at` é recusado pelo trigger (`23514`) mesmo
 * com um pagamento válido; o pagamento de outra conta é recusado pela chave composta (`23503`); o pedido `RECORDED` não
 * troca de pagamento nem volta; o `requested_at` não muda. A transição legítima com o mesmo pagamento passa, para as
 * recusas não serem obra de outra regra.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
class ReceiptRequestMigrationAttackTest(
    @Autowired iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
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

    @Test
    fun `an unallocated request recorded with a rewritten confirmation or a payment of another folio is refused`() {
        val payment = cashPayment(folio)
        val foreign = cashPayment(billing.openFolio())
        val request = unallocated()

        withClue("confirmed_at reescrito com pagamento real") {
            update(
                request,
                "status = 'RECORDED', payment_id = '$payment', confirmed_at = '$LATER', version = version + 1",
            ) shouldBe CHECK_VIOLATION
        }
        withClue("pagamento de outra conta") {
            update(request, "status = 'RECORDED', payment_id = '$foreign', version = version + 1") shouldBe
                FOREIGN_KEY_VIOLATION
        }
        withClue("requested_at alterado") {
            update(request, "requested_at = requested_at - interval '1 minute', version = version + 1") shouldBe
                CHECK_VIOLATION
        }
        withClue("a transição legítima passa") {
            update(request, "status = 'RECORDED', payment_id = '$payment', version = version + 1") shouldBe null
        }
    }

    @Test
    fun `a recorded request never changes its payment, its confirmation or its status`() {
        val payment = cashPayment(folio)
        val other = cashPayment(folio)
        val request = unallocated()
        update(request, "status = 'RECORDED', payment_id = '$payment', version = version + 1") shouldBe null

        listOf(
            "payment_id = '$other'",
            "confirmed_at = '$LATER'",
            "status = 'UNALLOCATED', payment_id = NULL",
            "status = 'AWAITING_PAYMENT', payment_id = NULL, confirmed_at = NULL",
        ).forEach { change ->
            withClue(change) { update(request, "$change, version = version + 1") shouldBe CHECK_VIOLATION }
        }
        jdbc
            .sql("SELECT payment_id FROM billing.receipt_request WHERE id = :id")
            .param("id", request)
            .query(UUID::class.java)
            .single() shouldBe payment
    }

    @Test
    fun `the method, the request instant and the id never change in any status`() {
        val awaiting = insertRow("AWAITING_PAYMENT", null)
        val payment = cashPayment(folio)
        val recorded = unallocated()
        update(recorded, "status = 'RECORDED', payment_id = '$payment', version = version + 1") shouldBe null

        listOf(awaiting, unallocated(), recorded).forEach { id ->
            listOf(
                "method = 'CREDIT_CARD'",
                "requested_at = requested_at + interval '1 second'",
                "id = gen_random_uuid()",
            ).forEach { change ->
                withClue("$id: $change") { update(id, "$change, version = version + 1") shouldBe CHECK_VIOLATION }
            }
        }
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

    private fun cashPayment(folio: UUID): UUID =
        with(billing) {
            pay(folio, cashier, mapOf("method" to "CASH", "amount" to "10.00", "tendered" to "10.00"))
                .expect(CREATED)
                .uuid("id")
        }

    private fun unallocated(): UUID = insertRow("UNALLOCATED", CONFIRMED)

    private fun update(
        id: UUID,
        set: String,
    ): String? =
        try {
            jdbc.sql("UPDATE billing.receipt_request SET $set WHERE id = :id").param("id", id).update()
            null
        } catch (e: DataAccessException) {
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val CONFIRMED = "2026-11-24T10:00:00Z"
        const val LATER = "2026-11-24T11:00:00Z"
        const val CREATED = 201
        const val CHECK_VIOLATION = "23514"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}
