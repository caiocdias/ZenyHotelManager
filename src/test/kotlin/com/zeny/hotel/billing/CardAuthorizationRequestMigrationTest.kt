package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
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
 * A tabela `billing.card_authorization_request` (E04 do M7, D1): o valor de 0,01 a 1.000.000,00, a conta existente, a
 * pré-autorização do `payments` única e a linha que nunca muda nem é apagada (nem pelo dono, nem pelo papel da
 * aplicação).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
class CardAuthorizationRequestMigrationTest(
    @Autowired iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired flyway: Flyway,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val folio = billing.openFolio()

    @Test
    fun `the amount is checked from 0,01 to 1000000,00 and the authorization is unique`() {
        val authorization = UUID.randomUUID()

        insert(authorization = authorization) shouldBe null
        insert(authorization = authorization) shouldBe UNIQUE_VIOLATION
        insert(amount = "0.00") shouldBe CHECK_VIOLATION
        insert(amount = "-1.00") shouldBe CHECK_VIOLATION
        insert(amount = "0.01") shouldBe null
        insert(amount = "1000000.01") shouldBe CHECK_VIOLATION
        insert(amount = "1000000.00") shouldBe null
    }

    @Test
    fun `the folio must exist`() {
        insert(folioId = UUID.randomUUID()) shouldBe FOREIGN_KEY_VIOLATION
    }

    @Test
    fun `a row never changes and is never deleted, by the app role or the owner`() {
        val id = UuidV7.generate()
        insert(id = id) shouldBe null

        listOf("amount = 1.00", "requested_by = gen_random_uuid()", "folio_id = folio_id").forEach { set ->
            sqlStateOf { update(jdbc, id, set) } shouldBe INSUFFICIENT_PRIVILEGE
            sqlStateOf { update(owner, id, set) } shouldBe RESTRICT_VIOLATION
        }
        sqlStateOf { delete(jdbc, id) } shouldBe INSUFFICIENT_PRIVILEGE
        sqlStateOf { delete(owner, id) } shouldBe RESTRICT_VIOLATION
    }

    private fun update(
        client: JdbcClient,
        id: UUID,
        set: String,
    ) = client.sql("UPDATE billing.card_authorization_request SET $set WHERE id = :id").param("id", id).update()

    private fun delete(
        client: JdbcClient,
        id: UUID,
    ) = client.sql("DELETE FROM billing.card_authorization_request WHERE id = :id").param("id", id).update()

    private fun insert(
        id: UUID = UuidV7.generate(),
        folioId: UUID = folio,
        authorization: UUID = UUID.randomUUID(),
        amount: String = "10.00",
    ): String? =
        sqlStateOf {
            jdbc
                .sql(
                    "INSERT INTO billing.card_authorization_request (id, folio_id, card_authorization_id, amount, " +
                        "requested_by, requested_at) VALUES (:id, :folio, :authorization, :amount, :by, now())",
                ).param("id", id)
                .param("folio", folioId)
                .param("authorization", authorization)
                .param("amount", BigDecimal(amount))
                .param("by", UuidV7.generate())
                .update()
        }

    private fun sqlStateOf(block: () -> Unit): String? =
        try {
            block()
            null
        } catch (e: DataAccessException) {
            generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        }

    private companion object {
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
        const val RESTRICT_VIOLATION = "23001"
        const val INSUFFICIENT_PRIVILEGE = "42501"
    }
}
