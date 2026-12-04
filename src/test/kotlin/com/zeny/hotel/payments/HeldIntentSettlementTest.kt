package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * A intenção Pix segura já final (E40 do M7): a `FAILED` que a E29 encerrou com o dinheiro sem dono aparece na lista,
 * e a resolução registra que o dinheiro foi devolvido fora do servidor (`RETURNED_OUTSIDE`), com aprovação, motivo e
 * trilha, tira o `held` e não muda a intenção nem as divergências; a pendente, a encerrada sem dinheiro e a resolvida
 * são recusadas.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, HeldIntentEvents::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldIntentSettlementTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
    @Autowired private val charges: PixChargeStore,
) {
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)

    private fun MockHttpServletResponse.body(): JsonNode = jsonMapper.readTree(getContentAsString(Charsets.UTF_8))

    private fun MockHttpServletResponse.code(
        status: Int,
        code: String,
    ): JsonNode {
        withClue(getContentAsString(Charsets.UTF_8)) {
            this.status shouldBe status
            body()["code"].asString() shouldBe code
        }
        return body()
    }

    /** Uma intenção Pix `AMOUNT_MISMATCH` encerrada pela E29 com o item do dinheiro sem dono. */
    private fun closedWithMoney(): HeldIntentTestSupport.Intent {
        val held = support.heldPix()
        support.close(support.manager(), held.id, support.closureRun(held)).status shouldBe OK
        return held
    }

    private fun listed(caller: HeldIntentTestSupport.Caller): Map<String, JsonNode> {
        val response = support.get(caller, "${HeldIntentTestSupport.FINAL_PATH}?limit=100")
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        return response.body()["items"].values().associateBy { it["intentId"].asString() }
    }

    private fun discrepancyRows(intent: UUID): List<String?> =
        jdbc
            .sql(
                "SELECT CAST(row_to_json(d) AS text) FROM payments.confirmation_discrepancy d " +
                    "WHERE intent_id = :id ORDER BY id",
            ).param("id", intent)
            .query(String::class.java)
            .list()

    @Test
    fun `lists the final held Pix intent and not the pending or the cleanly closed ones`() {
        val manager = support.manager()
        val money = closedWithMoney()
        val pending = support.heldPix()
        val clean = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        support.close(manager, clean.id, support.run(clean)).status shouldBe OK

        val items = listed(manager)

        assertSoftly {
            items.keys shouldContain money.id.toString()
            items.keys shouldNotContain pending.id.toString()
            items.keys shouldNotContain clean.id.toString()
            val shown = items.getValue(money.id.toString())
            shown["method"].asString() shouldBe "PIX"
            shown["holdReason"].asString() shouldBe "AMOUNT_MISMATCH"
            shown["status"].asString() shouldBe "FAILED"
            shown["amount"].asString() shouldBe "100.00"
            shown["provider"].asString() shouldBe money.provider
        }
    }

    @Test
    fun `records the money returned outside, drops held and keeps the intent and the discrepancies`() {
        val manager = support.manager()
        val held = closedWithMoney()
        charges.held(PaymentIntentId(held.id)) shouldBe true
        val before = discrepancyRows(held.id)

        val response = support.settle(manager, held.id, reason = "Devolvido pelo internet banking")

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            response.body()["intentId"].asString() shouldBe held.id.toString()
            response.body()["outcome"].asString() shouldBe "RETURNED_OUTSIDE"
            response.body()["status"].asString() shouldBe "FAILED"
            response.body()["approvedBy"].isNull shouldBe true
            support.status(held.id) shouldBe "FAILED"
            support.settlements(held.id) shouldBe 1L
            discrepancyRows(held.id) shouldBe before
            charges.held(PaymentIntentId(held.id)) shouldBe false
            listed(manager).keys shouldNotContain held.id.toString()
            support.failedEvents(held.id) shouldBe 1L
            val trail = support.fixtures.trail("payments.held-intent.settle")
            val after = trail.mapNotNull { it.after }.single { it.contains(held.id.toString()) }
            after shouldNotContain support.observedEndToEnd(held.id)
            after.contains("Devolvido pelo internet banking") shouldBe true
            after.contains("RETURNED_OUTSIDE") shouldBe true
        }
        // Repetir com outra chave: já resolvida.
        support.settle(manager, held.id).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")
        support.settlements(held.id) shouldBe 1L
    }

    @Test
    fun `refuses what is not a final held intent`() {
        val manager = support.manager()
        val pending = support.heldPix()
        val plain = support.fixtures.failed("10.00")
        val settled = closedWithMoney()
        support.settle(manager, settled.id).status shouldBe OK
        // Confirmada depois pelo valor certo: a divergência segue, mas sem a resolução da E29 não há prova de dinheiro.
        val confirmedLater =
            support.hold(
                support.fixtures
                    .succeeded("30.00")
                    .id.value,
            )
        charges.held(PaymentIntentId(confirmedLater.id)) shouldBe true

        assertSoftly {
            support.settle(manager, pending.id).code(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
            support.settle(manager, plain.id.value).code(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
            support.settle(manager, UUID.randomUUID()).code(NOT_FOUND, "PAYMENT_INTENT_NOT_FOUND")
            support.settle(manager, settled.id).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")
            support.settle(manager, confirmedLater.id).code(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
            listed(manager).keys shouldNotContain confirmedLater.id.toString()
            support.settlements(confirmedLater.id) shouldBe 0L
            support.settlements(pending.id) shouldBe 0L
            support.settlements(plain.id.value) shouldBe 0L
        }
    }

    @Test
    fun `needs the approval of a superior, and a token settles with the approver recorded`() {
        val held = closedWithMoney()
        val finance = support.finance()

        val required = support.settle(finance, held.id).code(FORBIDDEN, "APPROVAL_REQUIRED")
        support.settle(support.resolverOnly(), held.id).code(FORBIDDEN, "PERMISSION_DENIED")
        support.settle(support.manager(), held.id, key = null).code(BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED")
        support.settle(support.manager(), held.id, reason = "x").status shouldBe BAD_REQUEST
        support.settle(support.manager(), held.id, reason = "cartao 4111111111111111").status shouldBe BAD_REQUEST
        support.settlements(held.id) shouldBe 0L
        assertSoftly {
            required["action"].asString() shouldBe "payments.held-intent.settle"
            required["permission"].asString() shouldBe "payments.heldIntents.resolve"
            required["resourceRef"].asString() shouldBe "payments.payment-intent:${held.id}"
        }
        val approver = support.approver()
        val token = support.approval(finance, required, approver)

        val response = support.settle(finance, held.id, token = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        response.body()["approvedBy"].asString() shouldBe
            approver.first.id.value
                .toString()
        jdbc
            .sql("SELECT approved_by FROM payments.held_intent_settlement WHERE intent_id = :id")
            .param("id", held.id)
            .query(UUID::class.java)
            .single() shouldBe approver.first.id.value
    }

    @Test
    fun `the settlement table is append-only`() {
        val held = closedWithMoney()
        support.settle(support.manager(), held.id).status shouldBe OK

        val update =
            runCatching {
                jdbc
                    .sql("UPDATE payments.held_intent_settlement SET reason = 'outro motivo' WHERE intent_id = :id")
                    .param("id", held.id)
                    .update()
            }
        val delete =
            runCatching {
                jdbc
                    .sql("DELETE FROM payments.held_intent_settlement WHERE intent_id = :id")
                    .param("id", held.id)
                    .update()
            }

        assertSoftly {
            update.isFailure shouldBe true
            delete.isFailure shouldBe true
            support.settlements(held.id) shouldBe 1L
        }
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
    }
}
