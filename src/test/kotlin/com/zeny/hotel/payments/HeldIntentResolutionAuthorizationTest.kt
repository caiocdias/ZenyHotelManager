package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.RoleTemplate
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.Optional
import java.util.UUID

/**
 * A autorização do encerramento da intenção segura (E29 do M7, D7): a permissão sensível `payments.heldIntents.resolve`
 * (modelo Gerente) e a de conciliar; sem a primeira, a aprovação de um superior; a recusa por regra não consome o
 * token, e a aprovação fica no resultado e na trilha.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, HeldIntentEvents::class)
@Suppress("LongParameterList") // os beans do apoio
class HeldIntentResolutionAuthorizationTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
) {
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)

    private fun MockHttpServletResponse.problem(
        status: Int,
        code: String,
    ): JsonNode {
        withClue(getContentAsString(Charsets.UTF_8)) { this.status shouldBe status }
        val body = jsonMapper.readTree(getContentAsString(Charsets.UTF_8))
        body["code"].asString() shouldBe code
        return body
    }

    @Test
    fun `the permission is sensitive, ALL scope and in the manager template only`() {
        val definition = PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.HELD_INTENTS_RESOLVE }

        definition.code.value shouldBe "payments.heldIntents.resolve"
        definition.sensitive shouldBe true
        definition.scopes shouldBe setOf(PermissionScope.ALL)
        definition.templates.keys shouldBe setOf(RoleTemplate.MANAGER)
    }

    @Test
    fun `the user with the sensitive permission closes with no token and no approval`() {
        val held = support.heldPix()

        val response = support.close(support.manager(), held.id, support.closureRun(held))

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        jsonMapper.readTree(response.getContentAsString(Charsets.UTF_8))["approvedBy"].isNull shouldBe true
        approvedBy(held.id) shouldBe null
    }

    @Test
    fun `finance with no token needs the approval and without the manage permission is denied`() {
        val held = support.heldPix()
        val run = support.closureRun(held)

        val required = support.close(support.finance(), held.id, run).problem(FORBIDDEN, "APPROVAL_REQUIRED")
        support.close(support.resolverOnly(), held.id, run).problem(FORBIDDEN, "PERMISSION_DENIED")

        assertSoftly {
            required["action"].asString() shouldBe "payments.held-intent.close"
            required["permission"].asString() shouldBe "payments.heldIntents.resolve"
            required["resourceRef"].asString() shouldBe "payments.payment-intent:${held.id}"
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
        }
    }

    @Test
    fun `finance with a manager token closes, and the approval is recorded and in the trail`() {
        val held = support.heldPix()
        val run = support.closureRun(held)
        val finance = support.finance()
        val approver = support.approver()
        val required = support.close(finance, held.id, run).problem(FORBIDDEN, "APPROVAL_REQUIRED")
        val token = support.approval(finance, required, approver)

        val response = support.close(finance, held.id, run, token = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            jsonMapper.readTree(response.getContentAsString(Charsets.UTF_8))["approvedBy"].asString() shouldBe
                approver.first.id.value
                    .toString()
            approvedBy(held.id) shouldBe approver.first.id.value
            approvalsInTrail(held.id) shouldBe 1L
        }
    }

    @Test
    fun `a refusal by rule does not consume the token`() {
        val held = support.heldPix()
        val finance = support.finance()
        val approver = support.approver()
        val required = support.close(finance, held.id, support.closureRun(held)).problem(FORBIDDEN, "APPROVAL_REQUIRED")
        val token = support.approval(finance, required, approver)

        support
            .close(finance, held.id, support.run(held, covering = false), token = token)
            .problem(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        val again = support.close(finance, held.id, support.closureRun(held), token = token)

        withClue(again.getContentAsString(Charsets.UTF_8)) { again.status shouldBe OK }
        support.status(held.id) shouldBe "FAILED"
        approvedBy(held.id).shouldNotBeNull()
    }

    private fun approvedBy(intent: UUID): UUID? =
        jdbc
            .sql("SELECT approved_by FROM payments.held_intent_resolution WHERE intent_id = :id")
            .param("id", intent)
            .query { rs, _ -> Optional.ofNullable(rs.getObject(1, UUID::class.java)) }
            .single()
            .orElse(null)

    private fun approvalsInTrail(intent: UUID): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE action = 'payments.held-intent.close' " +
                    "AND approval_id IS NOT NULL AND entity_id = :id",
            ).param("id", resolutionId(intent).toString())
            .query(Long::class.java)
            .single()

    private fun resolutionId(intent: UUID): UUID =
        jdbc
            .sql("SELECT id FROM payments.held_intent_resolution WHERE intent_id = :id")
            .param("id", intent)
            .query(UUID::class.java)
            .single()

    private companion object {
        const val OK = 200
        const val FORBIDDEN = 403
        const val UNPROCESSABLE = 422
    }
}
