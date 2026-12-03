package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationRunDraft
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.ReconciliationWindow
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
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
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador à resolução das intenções seguras (E29 do M7): a borda da janela da prova do encerramento (D5),
 * o token de aprovação ligado à ação e ao recurso (D7), a corrida de duas confirmações, a resolução que espera a trava
 * de um escritor concorrente (`409`, nunca `500`) e a que perde para a confirmação automática (`422`), e o item cujo
 * id do provedor não é um `endToEndId` (D4).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, HeldIntentEvents::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um teste por ataque
class HeldIntentAttackTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired private val store: ReconciliationStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired discrepancies: ConfirmationDiscrepancyStore,
    @Autowired events: HeldIntentEvents,
    @Autowired private val properties: PaymentsProperties,
) {
    private val support =
        HeldIntentTestSupport(iam, mockMvc, jsonMapper, jdbc, store, intents, transactions, discrepancies, events)

    private fun MockHttpServletResponse.body(): JsonNode = jsonMapper.readTree(getContentAsString(Charsets.UTF_8))

    private fun MockHttpServletResponse.problem(
        status: Int,
        code: String,
    ): JsonNode {
        withClue(getContentAsString(Charsets.UTF_8)) {
            this.status shouldBe status
            body()["code"].asString() shouldBe code
        }
        return body()
    }

    /**
     * Uma execução PROVIDER com a janela estrita exata `[start, end)` e só a transação do `endToEndId` observado na
     * divergência (outro valor: o dinheiro sem dono), que a prova do encerramento da `AMOUNT_MISMATCH` exige (D5, I1).
     */
    private fun runWithWindow(
        intent: HeldIntentTestSupport.Intent,
        start: Instant,
        end: Instant,
    ): UUID {
        val observed = support.observedEndToEnd(intent.id)
        val items = listOf(support.item(intent, amount = OBSERVED_AMOUNT, endToEndId = observed))
        val day = LocalDate.ofInstant(start, ZoneOffset.UTC)
        val id = UuidV7.generate()
        store.add(
            ReconciliationRunDraft(
                id,
                ReconciliationRequest(
                    PaymentProviderCode(intent.provider),
                    null,
                    day,
                    day,
                    statementFormat = null,
                ),
                ReconciliationSource.PROVIDER,
                ReconciliationWindow(start, end, start, end, ZoneOffset.UTC),
                items.size,
                0,
                0,
                items.size,
                Instant.now(),
                null,
            ),
            items,
        )
        return id
    }

    private fun margin(): Duration = maxOf(properties.reconciliation.edgeTolerance, properties.pix.expiryGrace)

    @Test
    fun `the closure window is inclusive at the creation and strict at the expiry plus the margin`() {
        val manager = support.manager()
        val covered = support.heldPix()
        val shortAtEnd = support.heldPix()
        val lateAtStart = support.heldPix()
        val micro = Duration.of(1, ChronoUnit.MICROS)

        val ok =
            support.close(
                manager,
                covered.id,
                runWithWindow(covered, covered.createdAt, covered.expiresAt + margin() + micro),
            )
        val endEqual =
            support.close(
                manager,
                shortAtEnd.id,
                runWithWindow(shortAtEnd, shortAtEnd.createdAt, shortAtEnd.expiresAt + margin()),
            )
        val startAfter =
            support.close(
                manager,
                lateAtStart.id,
                runWithWindow(lateAtStart, lateAtStart.createdAt + micro, lateAtStart.expiresAt + margin() + micro),
            )

        withClue(ok.getContentAsString(Charsets.UTF_8)) { ok.status shouldBe OK }
        endEqual.problem(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        startAfter.problem(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")
        assertSoftly {
            support.status(shortAtEnd.id) shouldBe "PENDING"
            support.status(lateAtStart.id) shouldBe "PENDING"
            support.resolutions(shortAtEnd.id) shouldBe 0L
        }
    }

    @Test
    fun `an approval token for one intent does not close another`() {
        val finance = support.finance()
        val approver = support.approver()
        val first = support.heldPix()
        val second = support.heldPix()
        val required =
            support.close(finance, first.id, support.closureRun(first)).problem(FORBIDDEN, "APPROVAL_REQUIRED")
        val token = support.approval(finance, required, approver)

        val response = support.close(finance, second.id, support.closureRun(second), token = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe FORBIDDEN }
        assertSoftly {
            support.status(second.id) shouldBe "PENDING"
            support.resolutions(second.id) shouldBe 0L
            support.failedEvents(second.id) shouldBe 0L
        }
    }

    @Test
    fun `an approval token for the closure does not confirm the same intent`() {
        val finance = support.finance()
        val approver = support.approver()
        val held = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val item = support.item(held)
        support.run(held, listOf(item))
        val required = support.close(finance, held.id, support.run(held)).problem(FORBIDDEN, "APPROVAL_REQUIRED")
        val token = support.approval(finance, required, approver)

        val response = support.confirm(finance, held.id, item.id, token = token)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe FORBIDDEN }
        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
            support.succeededEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `two simultaneous confirmations of the same intent end with one winner and one event`() {
        val manager = support.manager()
        val held = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val item = support.item(held)
        support.run(held, listOf(item))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val statuses =
            try {
                List(2) {
                    pool.submit(
                        Callable {
                            start.await()
                            support.confirm(manager, held.id, item.id).status
                        },
                    )
                }.also { start.countDown() }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertSoftly {
            statuses.sorted() shouldBe listOf(OK, CONFLICT)
            support.resolutions(held.id) shouldBe 1L
            support.succeededEvents(held.id) shouldBe 1L
            support.status(held.id) shouldBe "SUCCEEDED"
        }
    }

    @Test
    fun `a resolution that waits past the lock timeout is a concurrent update conflict and writes nothing`() {
        val manager = support.manager()
        val held = support.heldPix()
        val run = support.closureRun(held)
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val holder =
            pool.submit {
                transactions.executeWithoutResult {
                    jdbc
                        .sql("SELECT id FROM payments.payment_intent WHERE id = :id FOR UPDATE")
                        .param("id", held.id)
                        .query(UUID::class.java)
                        .single()
                    locked.countDown()
                    release.await(LOCK_HOLD_SECONDS, TimeUnit.SECONDS)
                }
            }
        try {
            locked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
            val response = support.close(manager, held.id, run)
            release.countDown()
            response.problem(CONFLICT, "CONCURRENT_UPDATE")
        } finally {
            release.countDown()
            holder.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            pool.shutdownNow()
        }
        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
            support.failedEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `a closure that loses the lock to the automatic confirmation is refused as not held`() {
        val manager = support.manager()
        val held = support.heldPix()
        val run = support.closureRun(held)
        val locked = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val confirmation =
                pool.submit {
                    transactions.executeWithoutResult {
                        val intent = checkNotNull(intents.intentForUpdate(PaymentIntentId(held.id)))
                        locked.countDown()
                        // Dá tempo à resolução de chegar à trava antes do commit da confirmação.
                        Thread.sleep(CONFIRMATION_DELAY_MILLIS)
                        val endToEndId = PaymentIntentFixtures.endToEndId()
                        intent.markSucceeded(intent.providerReference, Instant.now(), endToEndId)
                        intents.flush()
                    }
                }
            locked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
            val response = support.close(manager, held.id, run)
            confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

            response.problem(UNPROCESSABLE, "PAYMENT_INTENT_NOT_HELD")
        } finally {
            pool.shutdownNow()
        }
        assertSoftly {
            support.status(held.id) shouldBe "SUCCEEDED"
            support.resolutions(held.id) shouldBe 0L
            support.failedEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `a card transaction with the pix txid and amount does not prove the pix confirmation`() {
        val manager = support.manager()
        val held = support.heldPix(kind = ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val item = support.cardItem(held, paymentId = "PAY123456789")
        support.run(held, listOf(item))

        support.confirm(manager, held.id, item.id).problem(UNPROCESSABLE, "HELD_INTENT_PROOF_MISMATCH")

        assertSoftly {
            support.status(held.id) shouldBe "PENDING"
            support.resolutions(held.id) shouldBe 0L
            support.succeededEvents(held.id) shouldBe 0L
        }
    }

    @Test
    fun `the list walks every page once, newest first, with a twice held intent shown once`() {
        val manager = support.manager()
        val twice = support.heldPix()
        support.hold(twice.id, ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        val mine = listOf(twice.id, support.heldPix().id, support.heldPix().id)
        val seen = mutableListOf<UUID>()
        var cursor: String? = null
        var pages = 0
        do {
            val query = cursor?.let { "&cursor=" + java.net.URLEncoder.encode(it, Charsets.UTF_8) }.orEmpty()
            val response = support.get(manager, "${HeldIntentTestSupport.PATH}?limit=2$query")
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe OK }
            val body = response.body()
            body["items"].values().forEach { seen += UUID.fromString(it["intentId"].asString()) }
            cursor = body["nextCursor"]?.takeUnless { it.isNull }?.asString()
            pages++
        } while (cursor != null && pages < MAX_PAGES)

        assertSoftly {
            seen.toSet().size shouldBe seen.size
            seen shouldBe seen.sortedDescending()
            mine.forEach { id -> seen.count { it == id } shouldBe 1 }
        }
    }

    @Test
    fun `the list refuses a forged cursor and a caller without the manage permission`() {
        support
            .get(support.manager(), "${HeldIntentTestSupport.PATH}?cursor=not-a-cursor")
            .problem(BAD_REQUEST, "INVALID_CURSOR")
        support.get(support.resolverOnly(), HeldIntentTestSupport.PATH).problem(FORBIDDEN, "PERMISSION_DENIED")
    }

    @Test
    fun `the reason is accepted at exactly 3 and 500 characters`() {
        val manager = support.manager()
        val three = support.heldPix()
        val fiveHundred = support.heldPix()

        val short = support.close(manager, three.id, support.closureRun(three), reason = "abc")
        val longRun = support.closureRun(fiveHundred)
        val long = support.close(manager, fiveHundred.id, longRun, reason = "a".repeat(MAX_REASON))

        withClue(short.getContentAsString(Charsets.UTF_8)) { short.status shouldBe OK }
        withClue(long.getContentAsString(Charsets.UTF_8)) { long.status shouldBe OK }
    }

    private companion object {
        const val OK = 200
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val UNPROCESSABLE = 422
        const val TIMEOUT_SECONDS = 60L
        const val LOCK_HOLD_SECONDS = 30L
        const val CONFIRMATION_DELAY_MILLIS = 1500L
        const val MAX_REASON = 500
        const val MAX_PAGES = 1000
        const val OBSERVED_AMOUNT = "90.00"
    }
}
