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
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A confirmação da intenção Pix segura pela prova da conciliação (E29 do M7, D4, D6 e D7): o item casado confirma com
 * o `endToEndId` e o instante do provedor (limitado à vida da intenção), as provas que não servem são recusadas sem
 * gravar, e a confirmação corre com o encerramento e com outra intenção sem `500`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, HeldIntentEvents::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por critério
class HeldIntentPixConfirmationTest(
    @Autowired iam: IamTestSupport,
    @Autowired jdbc: JdbcClient,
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
    fun `confirmsWithMatchingItem`() {
        val manager = support.manager()
        val held = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val occurredAt = held.createdAt.plusMillis(1)
        val item = support.item(held, endToEndId = endToEndId, at = occurredAt)
        support.run(held, listOf(item))

        val response = support.confirm(manager, held.id, item.id)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        val trail = support.fixtures.trail("payments.held-intent.confirm")
        assertSoftly {
            response.body()["action"].asString() shouldBe "CONFIRMED"
            response.body()["status"].asString() shouldBe "SUCCEEDED"
            support.status(held.id) shouldBe "SUCCEEDED"
            support.endToEndId(held.id) shouldBe endToEndId
            support.succeededAt(held.id) shouldBe occurredAt
            support.succeededEvents(held.id) shouldBe 1L
            support.resolutions(held.id) shouldBe 1L
            trail.isNotEmpty() shouldBe true
            trail.forEach { it.after.orEmpty() shouldNotContain endToEndId }
        }
    }

    @Test
    fun `the confirmation instant is limited to the life of the intent`() {
        val manager = support.manager()
        val held = support.heldPix()
        val item = support.item(held, at = held.createdAt - Duration.ofHours(3))
        support.run(held, listOf(item))

        val response = support.confirm(manager, held.id, item.id)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
        support.succeededAt(held.id) shouldBe held.createdAt
    }

    @Test
    fun `refusesConfirmationWithoutProof`() {
        val manager = support.manager()
        val held = support.heldPix()
        val otherIntent = support.heldPix()
        val takenEndToEndId = PaymentIntentFixtures.endToEndId()
        support.fixtures.succeeded(held.amount, takenEndToEndId)
        val refusals =
            mapOf(
                "an item of another intent" to
                    support.item(held, ourReference = otherIntent.txid).also { support.run(held, listOf(it)) },
                "an amount off by one cent" to
                    support.item(held, amount = "100.01").also { support.run(held, listOf(it)) },
                "an endToEndId that pays another intent" to
                    support.item(held, endToEndId = takenEndToEndId).also { support.run(held, listOf(it)) },
                "an item of another provider" to
                    support.item(held).also { support.run(held, listOf(it), provider = "OTHER_PSP") },
                "an item of a statement run" to
                    support.item(held).also { support.run(held, listOf(it), source = ReconciliationSource.STATEMENT) },
            )

        refusals.forEach { (name, item) ->
            withClue(name) {
                support.confirm(manager, held.id, item.id).code(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
            }
        }
        support
            .confirm(
                manager,
                held.id,
                UUID.randomUUID(),
            ).code(BAD_REQUEST, "HELD_INTENT_UNKNOWN_RECONCILIATION_ITEM")
        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
            support.succeededEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `confirmationRacesClosure`() {
        val manager = support.manager()
        val held = support.heldPix()
        val item = support.item(held)
        support.run(held, listOf(item))
        val closeRun = support.closureRun(held)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val statuses =
            try {
                listOf(
                    pool.submit(
                        Callable {
                            start.await()
                            support.confirm(manager, held.id, item.id).status
                        },
                    ),
                    pool.submit(
                        Callable {
                            start.await()
                            support.close(manager, held.id, closeRun).status
                        },
                    ),
                ).also { start.countDown() }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertSoftly {
            statuses.sorted() shouldBe listOf(OK, CONFLICT)
            support.resolutions(held.id) shouldBe 1L
            (support.succeededEvents(held.id) + support.failedEvents(held.id)) shouldBe 1L
        }
    }

    @Test
    fun `endToEndIdRaceIsConflict`() {
        val manager = support.manager()
        val first = support.heldPix()
        val second = support.heldPix()
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val firstItem = support.item(first, endToEndId = endToEndId)
        val secondItem = support.item(second, endToEndId = endToEndId)
        support.run(first, listOf(firstItem))
        support.run(second, listOf(secondItem))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val statuses =
            try {
                listOf(first to firstItem, second to secondItem)
                    .map { (intent, item) ->
                        pool.submit(
                            Callable {
                                start.await()
                                support.confirm(manager, intent.id, item.id).status
                            },
                        )
                    }.also { start.countDown() }
                    .map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertSoftly {
            // O perdedor vê a corrida no índice (409) ou, se chegou depois do commit, a prova já gasta (422).
            statuses.count { it == OK } shouldBe 1
            statuses.filter { it != OK }.all { it == CONFLICT || it == UNPROCESSABLE } shouldBe true
            (support.succeededEvents(first.id) + support.succeededEvents(second.id)) shouldBe 1L
        }
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val TIMEOUT_SECONDS = 60L
    }
}
