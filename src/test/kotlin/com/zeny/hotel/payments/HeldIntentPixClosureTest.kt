package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O encerramento da intenção Pix segura (E29 do M7, D1 a D3 e D5 a D9): a lista, o encerramento com a prova da execução
 * (o item do dinheiro sem dono ou nenhum), as recusas sem prova, a intenção não segura e a segunda resolução, a corrida
 * e o motivo com a `Idempotency-Key`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, HeldIntentEvents::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldIntentPixClosureTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired store: ReconciliationStore,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
) {
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)
    private val json = jsonMapper

    private fun MockHttpServletResponse.body(): JsonNode = json.readTree(getContentAsString(Charsets.UTF_8))

    private fun MockHttpServletResponse.code(
        status: Int,
        code: String,
    ) {
        withClue(getContentAsString(Charsets.UTF_8)) {
            this.status shouldBe status
            body()["code"].asString() shouldBe code
        }
    }

    @Test
    fun `list shows only pending held intents without resolution`() {
        val manager = support.manager()
        val mismatch = support.heldPix()
        val duplicate = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val plain = support.fixtures.pending("10.00")
        val succeeded =
            support.hold(
                support.fixtures
                    .succeeded("20.00")
                    .id.value,
            )
        val resolved = support.heldPix()
        support.close(manager, resolved.id, support.closureRun(resolved)).status shouldBe OK

        val response = support.get(manager, "${HeldIntentTestSupport.PATH}?limit=100")

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        val items = response.body()["items"].values().toList()
        val ids = items.map { UUID.fromString(it["intentId"].asString()) }
        assertSoftly {
            ids shouldContain mismatch.id
            ids shouldContain duplicate.id
            ids shouldNotContain plain.id.value
            ids shouldNotContain succeeded.id
            ids shouldNotContain resolved.id
            ids.indexOf(duplicate.id) shouldBe ids.indexOf(mismatch.id) - 1
            val shown = items.single { it["intentId"].asString() == mismatch.id.toString() }
            shown["holdReason"].asString() shouldBe "AMOUNT_MISMATCH"
            shown["method"].asString() shouldBe "PIX"
            shown["provider"].asString() shouldBe mismatch.provider
            shown["amount"].asString() shouldBe "100.00"
            items.single { it["intentId"].asString() == duplicate.id.toString() }["holdReason"].asString() shouldBe
                "DUPLICATE_END_TO_END_ID"
        }
    }

    @Test
    fun `closes an amount mismatch keeping the money item and the discrepancies`() {
        val manager = support.manager()
        val held = support.heldPix()
        val money = support.item(held, amount = "90.00", endToEndId = support.observedEndToEnd(held.id))
        val run = support.run(held, listOf(money))
        val before = discrepancyRows(held.id)

        val response = support.close(manager, held.id, run)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            response.body()["action"].asString() shouldBe "CLOSED"
            response.body()["status"].asString() shouldBe "FAILED"
            response.body()["intentId"].asString() shouldBe held.id.toString()
            support.status(held.id) shouldBe "FAILED"
            failureReason(held.id) shouldBe "HELD_INTENT_CLOSED"
            support.failedEvents(held.id) shouldBe 1L
            resolutionItem(held.id) shouldBe money.id
            discrepancyRows(held.id) shouldBe before
        }
    }

    @Test
    fun `closes a duplicate when the transaction pays another intent`() {
        val manager = support.manager()
        val held = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val other = support.fixtures.succeeded(held.amount, endToEndId)
        val run = support.run(held, listOf(support.matched(held, other.id.value, endToEndId)))

        val response = support.close(manager, held.id, run)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        assertSoftly {
            support.status(held.id) shouldBe "FAILED"
            resolutionItem(held.id) shouldBe null
        }
    }

    @Test
    fun `refuses an amount mismatch closure when the run misses the transaction of the observed end to end id`() {
        val manager = support.manager()
        val held = support.heldPix()
        val other = support.item(held, amount = "90.00")
        val incomplete = support.run(held, listOf(other))

        support.close(manager, held.id, support.run(held)).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        support.close(manager, held.id, incomplete).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
        }

        support.close(manager, held.id, support.closureRun(held)).status shouldBe OK
        resolutionItem(held.id) shouldNotBe null
    }

    @Test
    fun `refuses a closure without proof and writes nothing`() {
        val manager = support.manager()
        val held = support.heldPix()
        val pays = support.item(held)
        val refusals =
            mapOf(
                "a run that does not cover the validity" to support.run(held, covering = false),
                "a run of another provider" to support.run(held, provider = "OTHER_PSP"),
                "a statement run" to support.run(held, source = ReconciliationSource.STATEMENT),
                "an item that pays the intent" to support.run(held, listOf(pays)),
            )

        refusals.forEach { (name, run) ->
            withClue(name) { support.close(manager, held.id, run).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH") }
        }
        support.close(manager, held.id, UUID.randomUUID()).code(BAD_REQUEST, "HELD_INTENT_UNKNOWN_RECONCILIATION_RUN")
        support
            .close(manager, UUID.randomUUID(), support.run(held))
            .code(NOT_FOUND, "PAYMENT_INTENT_NOT_FOUND")
        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
            support.failedEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `refuses the intents that are not held and a second resolution`() {
        val manager = support.manager()
        val plain =
            support.intentOf(
                support.fixtures
                    .pending("10.00")
                    .id.value,
            )
        val succeeded =
            support.intentOf(
                support.fixtures
                    .succeeded("10.00")
                    .id.value,
            )
        val held = support.heldPix()
        val run = support.closureRun(held)

        support.close(manager, plain.id, support.run(plain)).code(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
        support.close(manager, succeeded.id, support.run(succeeded)).code(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
        support.close(manager, held.id, run).status shouldBe OK
        support.close(manager, held.id, run).code(CONFLICT, "PAYMENT_INTENT_ALREADY_RESOLVED")

        support.resolutions(held.id) shouldBe 1L
    }

    @Test
    fun `two simultaneous closures end with one winner and one event`() {
        val manager = support.manager()
        val held = support.heldPix()
        val run = support.closureRun(held)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val statuses =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            start.await()
                            support.close(manager, held.id, run).status
                        },
                    )
                }.also { start.countDown() }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertSoftly {
            statuses.sorted() shouldBe listOf(OK, CONFLICT)
            support.resolutions(held.id) shouldBe 1L
            support.failedEvents(held.id) shouldBe 1L
        }
    }

    @Test
    fun `the reason and the idempotency key are enforced`() {
        val manager = support.manager()
        val held = support.heldPix()
        val run = support.closureRun(held)
        val card = "4111111111111111"

        listOf("", "   ", "a".repeat(501), "Pago no cartao $card").forEach { reason ->
            val response = support.close(manager, held.id, run, reason = reason)
            withClue("reason of ${reason.length} characters") {
                response.status shouldBe BAD_REQUEST
                response.getContentAsString(Charsets.UTF_8) shouldNotContain card
            }
        }
        support.close(manager, held.id, run, key = null).code(BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED")
        support.resolutions(held.id) shouldBe 0L

        val key = UUID.randomUUID().toString()
        val first = support.close(manager, held.id, run, key = key)
        val second = support.close(manager, held.id, run, key = key)

        assertSoftly {
            first.status shouldBe OK
            second.status shouldBe OK
            second.getContentAsString(Charsets.UTF_8) shouldBe first.getContentAsString(Charsets.UTF_8)
            support.resolutions(held.id) shouldBe 1L
            support.failedEvents(held.id) shouldBe 1L
        }
    }

    private fun discrepancyRows(intent: UUID): List<String?> =
        jdbc
            .sql(
                "SELECT id::text || '|' || kind || '|' || observed_amount FROM payments.confirmation_discrepancy " +
                    "WHERE intent_id = :id ORDER BY id",
            ).param("id", intent)
            .query(String::class.java)
            .list()

    private fun failureReason(intent: UUID): String? =
        jdbc
            .sql("SELECT failure_reason FROM payments.payment_intent WHERE id = :id")
            .param("id", intent)
            .query(String::class.java)
            .single()

    private fun resolutionItem(intent: UUID): UUID? =
        jdbc
            .sql(
                "SELECT COALESCE(reconciliation_item_id::text, '-') FROM payments.held_intent_resolution " +
                    "WHERE intent_id = :id",
            ).param("id", intent)
            .query(String::class.java)
            .single()
            .takeIf { it != "-" }
            ?.let(UUID::fromString)

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val NOT_FOUND = 404
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val TIMEOUT_SECONDS = 60L
    }
}
