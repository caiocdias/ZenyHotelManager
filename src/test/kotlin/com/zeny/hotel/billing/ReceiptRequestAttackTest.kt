package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.any
import com.github.tomakehurst.wiremock.client.WireMock.anyUrl
import com.github.tomakehurst.wiremock.http.Fault
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.IDEMPOTENT_REPLAYED_HEADER
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Ataques do testador de etapa à E15 do M7 (lacunas anotadas pelas revisões das fatias): duas alocações simultâneas do
 * mesmo pedido "a alocar"; duas entregas simultâneas da mesma confirmação com o pedido `AWAITING_PAYMENT`; a
 * confirmação contra o encerramento da conta (nunca um `Payment` numa conta encerrada, nunca uma conta encerrada com
 * saldo); o ator da trilha (quem aloca, e o sistema na confirmação); o Review Focus 4 pelo HTTP (a repetição do `POST`
 * com a mesma `Idempotency-Key` depois do provedor fora do ar devolve a primeira resposta e não cria outra cobrança).
 * No mesmo contexto do [ReceiptRequestConcurrencyTest].
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val service: ReceiptRequestService,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing = receipts.billing

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `two allocations of the same unallocated request at once record one payment, one 200 and one 409`(): Unit =
        with(receipts) {
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val request = unallocated(folio, cashier())
                    val first = cashier()
                    val second = cashier()
                    val firstShift = billing.openShift(first.auth)
                    val secondShift = billing.openShift(second.auth)

                    val (a, b) =
                        race({ allocate(folio, request, first.auth) }, { allocate(folio, request, second.auth) })

                    listOf(a.status, b.status) shouldContainExactlyInAnyOrder listOf(OK, CONFLICT)
                    val loser = if (a.status == CONFLICT) a else b
                    with(billing) { loser.problem(CONFLICT, "RECEIPT_REQUEST_NOT_UNALLOCATED") }
                    paymentsOfIntent(intentOf(request)) shouldBe 1L
                    val payment = paymentsOf(folio).single()
                    val winnerShift = if (a.status == OK) firstShift else secondShift
                    val loserShift = if (a.status == OK) secondShift else firstShift
                    payment.shiftId shouldBe winnerShift
                    payment.receivedBy shouldBe (if (a.status == OK) first.id else second.id)
                    shift(winnerShift).expectedOf("PIX") shouldBe AMOUNT
                    shift(loserShift).expectedOf("PIX") shouldBe "0.00"
                    receipt(request).status shouldBe "RECORDED"
                    receipt(request).paymentId shouldBe payment.id
                    billing.balance(folio) shouldBe "-$AMOUNT"
                }
            }
        }

    @Test
    fun `an allocation arriving while another holds the request waits for it and is refused with 409`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val request = unallocated(folio, cashier())
            val first = cashier()
            val second = cashier()
            val firstShift = billing.openShift(first.auth)
            billing.openShift(second.auth)
            val pool = Executors.newFixedThreadPool(2)
            val late =
                try {
                    val (holder, held) =
                        holding(pool) {
                            actingAs(first.user.id) { service.allocate(FolioId(folio), ReceiptRequestId(request)) }
                        }
                    val late = pool.submit(Callable { allocate(folio, request, second.auth) })
                    awaitBlockedBy(holder.pid, late)
                    holder.release()
                    held.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).status.name shouldBe "RECORDED"
                    late.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } finally {
                    pool.shutdownNow()
                }

            with(billing) { late.problem(CONFLICT, "RECEIPT_REQUEST_NOT_UNALLOCATED") }
            paymentsOfIntent(intentOf(request)) shouldBe 1L
            paymentsOf(folio).single().shiftId shouldBe firstShift
            paymentsOf(folio).single().receivedBy shouldBe first.id
        }

    @Test
    fun `two deliveries of the same confirmation at once record one payment and neither fails`(): Unit =
        with(receipts) {
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val cashier = cashier()
                    val shift = billing.openShift(cashier.auth)
                    val request = request(folio, cashier)
                    val event = eventOf(request)

                    val (a, b) = race({ listener.on(event) }, { listener.on(event) })

                    a shouldBe Unit
                    b shouldBe Unit
                    paymentsOfIntent(intentOf(request)) shouldBe 1L
                    paymentsOf(folio).single().shiftId shouldBe shift
                    shift(shift).expectedOf("PIX") shouldBe AMOUNT
                    receipt(request).status shouldBe "RECORDED"
                    billing.balance(folio) shouldBe "-$AMOUNT"
                }
            }
        }

    @Test
    fun `a confirmation racing the close of the folio is recorded on the open folio or waits unallocated`(): Unit =
        with(receipts) {
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val cashier = cashier()
                    val shift = billing.openShift(cashier.auth)
                    val request = request(folio, cashier)
                    val event = eventOf(request)

                    val (confirmation, close) =
                        race(
                            { listener.on(event) },
                            { with(billing) { call(POST, "/api/v1/folios/$folio/close", admin) } },
                        )

                    confirmation shouldBe Unit
                    val folioStatus = billing.folio(folio)
                    when (receipt(request).status) {
                        "RECORDED" -> {
                            // O pagamento entrou com a conta aberta; o encerramento viu o saldo e foi recusado.
                            with(billing) { close.problem(CONFLICT, "FOLIO_BALANCE_NOT_ZERO") }
                            folioStatus["status"].asString() shouldBe "OPEN"
                            paymentsOf(folio).single().shiftId shouldBe shift
                            shift(shift).expectedOf("PIX") shouldBe AMOUNT
                        }

                        "UNALLOCATED" -> {
                            close.status shouldBe OK
                            folioStatus["status"].asString() shouldBe "CLOSED"
                            folioStatus["balance"].asString() shouldBe "0.00"
                            paymentsOf(folio).shouldBeEmpty()
                            shift(shift).expectedOf("PIX") shouldBe "0.00"
                        }

                        else -> {
                            error("pedido ${receipt(request).status} depois da confirmação")
                        }
                    }
                }
            }
        }

    @Test
    fun `the allocation is audited as who allocated and the confirmation as the system`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val asker = cashier()
            val request = unallocated(folio, asker)
            val allocator = cashier()
            billing.openShift(allocator.auth)

            allocate(folio, request, allocator.auth).status shouldBe OK

            val payment = paymentsOf(folio).single()
            auditUsers("billing.receipt-request.allocate", request) shouldBe listOf(allocator.id.toString())
            auditUsers("billing.receipt-request.allocate", payment.id) shouldBe listOf(allocator.id.toString())
            auditUsers("billing.receipt-request.confirm", request) shouldBe listOf(SYSTEM)
            auditUsers("billing.receipt-request.request", request) shouldBe listOf(asker.id.toString())
        }

    @Test
    fun `an ignored manual intent and a redelivery leave no confirmation trail`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            billing.openShift(cashier.auth)
            val manual =
                with(billing) {
                    pay(folio, cashier.auth, mapOf("method" to "PIX", "amount" to "80.00")).expect(CREATED)
                }
            val manualIntent = UUID.fromString(manual["paymentIntentId"].asString())
            val manualPayment = UUID.fromString(manual["id"].asString())
            val request = request(folio, cashier)
            val event = eventOf(request)
            val before = unattributedConfirmations()

            listener.on(event.copy(intentId = manualIntent, amount = Money.of("80.00")))

            paymentsOfIntent(manualIntent) shouldBe 1L
            auditUsers("billing.receipt-request.confirm", manualIntent).shouldBeEmpty()
            auditUsers("billing.receipt-request.confirm", manualPayment).shouldBeEmpty()
            unattributedConfirmations() shouldBe before

            listener.on(event)
            listener.on(event)

            receipt(request).status shouldBe "RECORDED"
            auditUsers("billing.receipt-request.confirm", request) shouldBe listOf(SYSTEM)
            unattributedConfirmations() shouldBe before
        }

    @Test
    fun `a repeat with the same key after the provider was down replays the response and creates no charge`(): Unit =
        with(billing) {
            listOf("503" to { FakePspTestServer.stubAny(SERVICE_UNAVAILABLE) }, "reset" to ::stubConnectionReset)
                .forEach { (outage, stubOutage) ->
                    withClue("provedor fora do ar: $outage") {
                        val folio = openFolio()
                        val cashier = receipts.cashier()
                        openShift(cashier.auth)
                        FakePspTestServer.server.resetMappings()
                        stubOutage()
                        val key = UuidV7.generate().toString()

                        val first = post(folio, cashier, key)
                        withClue(first.getContentAsString(Charsets.UTF_8)) { first.status shouldBe CREATED }
                        first.expect(CREATED)["pix"]["copyAndPaste"].isNull shouldBe true
                        first.expect(CREATED)["pix"]["requestStatus"].asString() shouldBe "PENDING"

                        FakePspTestServer.server.resetMappings()
                        receipts.stubCreateAnyCharge()
                        val servedBefore = FakePspServed.total()
                        val replay = post(folio, cashier, key)

                        replay.status shouldBe CREATED
                        replay.getHeader(IDEMPOTENT_REPLAYED_HEADER) shouldBe "true"
                        replay.getContentAsString(Charsets.UTF_8) shouldBe first.getContentAsString(Charsets.UTF_8)
                        FakePspServed.total() shouldBe servedBefore
                        rows("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id", folio) shouldBe 1L
                        rows("SELECT count(*) FROM payments.payment_intent WHERE target_id = :id", folio) shouldBe 1L
                    }
                }
        }

    private fun post(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        key: String,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/receipt-requests",
            operator.auth,
            mapOf("method" to "PIX", "amount" to AMOUNT, "deposit" to false),
            idempotencyKey = key,
        )

    private fun stubConnectionReset() {
        FakePspTestServer.server.stubFor(
            any(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)),
        )
    }

    /** Um pedido de [operator] confirmado (sem o proxy) depois de o turno dele fechar: `UNALLOCATED`, sem pagamento. */
    private fun ReceiptRequestFixtures.unallocated(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): UUID {
        val shift = billing.openShift(operator.auth)
        val request = request(folio, operator)
        closeShift(shift, operator).status shouldBe OK
        listener.on(eventOf(request))
        receipt(request).status shouldBe "UNALLOCATED"
        paymentsOf(folio).shouldBeEmpty()
        return request
    }

    /** A sessão que segura as travas de [work] até [Holder.release]: o pid dela. */
    private class Holder(
        val pid: Int,
        private val gate: CountDownLatch,
    ) {
        fun release() = gate.countDown()
    }

    /** Roda [work] numa transação de [pool] e a segura aberta (com as travas) até [Holder.release]. */
    private fun <T> holding(
        pool: ExecutorService,
        work: () -> T,
    ): Pair<Holder, Future<T>> {
        val ready = CompletableFuture<Int>()
        val gate = CountDownLatch(1)
        val done =
            pool.submit(
                Callable {
                    try {
                        transactions.execute {
                            val result = work()
                            ready.complete(jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single())
                            gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe true
                            result
                        }
                    } catch (failure: Throwable) {
                        ready.completeExceptionally(failure)
                        throw failure
                    }
                },
            )
        return Holder(ready.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), gate) to done
    }

    /** Espera alguma sessão esperar uma trava da sessão [holder] (`pg_blocking_pids`), com [waiting] ainda no ar. */
    private fun awaitBlockedBy(
        holder: Int,
        waiting: Future<*>,
    ) {
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until {
            withClue("terminou sem esperar a trava da sessão $holder") { waiting.isDone shouldBe false }
            jdbc
                .sql(
                    "SELECT count(*) FROM pg_stat_activity " +
                        "WHERE datname = current_database() AND :holder = ANY (pg_blocking_pids(pid))",
                ).param("holder", holder)
                .query(Int::class.java)
                .single() > 0
        }
    }

    /** Roda [block] com o ator [userId] no contexto de segurança (fora do `MockMvc`). */
    private fun <T> actingAs(
        userId: UserId,
        block: () -> T,
    ): T {
        val jwt =
            Jwt
                .withTokenValue("token")
                .header("alg", "none")
                .subject(userId.toString())
                .claim("sid", UuidV7.generate().toString())
                .build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt)
        try {
            return block()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    /** Roda [first] e [second] em duas threads soltas juntas por uma barreira; os dois resultados. */
    private fun <A, B> race(
        first: () -> A,
        second: () -> B,
    ): Pair<A, B> {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val a =
                pool.submit(
                    Callable {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        first()
                    },
                )
            val b =
                pool.submit(
                    Callable {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        second()
                    },
                )
            return a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to b.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    /** O usuário de cada entrada da trilha da [action] na entidade [entityId] (o sistema é [SYSTEM]). */
    private fun auditUsers(
        action: String,
        entityId: UUID,
    ): List<String?> =
        jdbc
            .sql(
                "SELECT coalesce(CAST(user_id AS text), :system) FROM audit.audit_entry " +
                    "WHERE action = :action AND entity_id = :entity AND outcome = 'SUCCEEDED'",
            ).param("system", SYSTEM)
            .param("action", action)
            .param("entity", entityId.toString())
            .query(String::class.java)
            .list()

    /** As entradas da trilha da confirmação sem entidade (uma confirmação ignorada que ainda gravasse trilha). */
    private fun unattributedConfirmations(): Long =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id IS NULL")
            .param("action", "billing.receipt-request.confirm")
            .query(Long::class.java)
            .single()

    private fun rows(
        sql: String,
        id: UUID,
    ): Long =
        jdbc
            .sql(sql)
            .param("id", id)
            .query(Long::class.java)
            .single()

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val CREATED = ReceiptRequestFixtures.CREATED
        const val CONFLICT = 409
        const val SERVICE_UNAVAILABLE = 503
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
        const val TIMEOUT_SECONDS = ReceiptRequestFixtures.TIMEOUT_SECONDS
        const val ROUNDS = 3
        const val SYSTEM = "system"
    }
}
