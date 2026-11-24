package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.CashierShiftService
import com.zeny.hotel.billing.application.PaymentSucceededListener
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
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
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
 * A confirmação do Pix no mesmo instante do fechamento do turno guardado (Review Focus 3 da E15 do M7): duas threads
 * reais, soltas por uma barreira, o `PaymentSucceededListener` (sem o proxy assíncrono) e o `POST …/close` do operador.
 * As duas travam o turno antes de tudo o mais que disputam, então o pagamento entra no turno antes do fechamento (e no
 * esperado conferido) ou fica fora dele ("a alocar", sem outro turno aberto); nunca num turno já `CLOSED`. As duas
 * ordens também são forçadas: uma sessão segura o turno (o fechamento, ou a confirmação) até a outra estar esperando a
 * trava dela (`pg_blocking_pids`), e só então confirma.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class ReceiptRequestConcurrencyTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val closer: CashierShiftService,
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
    fun `a confirmation racing the close of the stored shift is in the counted expected or outside the shift`(): Unit =
        with(receipts) {
            repeat(ROUNDS) { round ->
                withClue("rodada $round") {
                    val folio = billing.openFolio()
                    val cashier = cashier()
                    val shift = billing.openShift(cashier.auth)
                    val request = request(folio, cashier)
                    val event = eventOf(request)
                    val barrier = CyclicBarrier(2)
                    val pool = Executors.newFixedThreadPool(2)
                    val (confirmation, close) =
                        try {
                            val confirmation =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        listener.on(event)
                                    },
                                )
                            val close =
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        closeShift(shift, cashier)
                                    },
                                )
                            confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) to
                                close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        } finally {
                            pool.shutdownNow()
                        }

                    confirmation shouldBe Unit
                    close.status shouldBe OK
                    val closed = shift(shift)
                    closed["status"].asString() shouldBe "CLOSED"
                    when (receipt(request).status) {
                        "RECORDED" -> {
                            paymentsOf(folio).single().shiftId shouldBe shift
                            closed.countedOf("PIX") shouldBe AMOUNT
                        }

                        "UNALLOCATED" -> {
                            paymentsOf(folio).shouldBeEmpty()
                            closed.countedOf("PIX") shouldBe "0.00"
                        }

                        else -> {
                            error("pedido ${receipt(request).status} depois da confirmação")
                        }
                    }
                }
            }
        }

    @Test
    fun `a confirmation arriving while the close holds the stored shift waits and leaves it unallocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            val event = eventOf(request)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val (holder, close) =
                    holding(pool) { actingAs(cashier.user.id) { closer.close(CashierShiftId(shift), emptyList()) } }
                val confirmation = pool.submit(Callable { listener.on(event) })
                awaitBlockedBy(holder.pid, confirmation)
                holder.release()

                close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe Unit
            } finally {
                pool.shutdownNow()
            }

            receipt(request).status shouldBe "UNALLOCATED"
            paymentsOf(folio).shouldBeEmpty()
            shift(shift).countedOf("PIX") shouldBe "0.00"
        }

    @Test
    fun `a close that arrives while the confirmation holds the stored shift waits and counts the payment`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val request = request(folio, cashier)
            val event = eventOf(request)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val (holder, confirmation) = holding(pool) { listener.on(event) }
                val close = pool.submit(Callable { closeShift(shift, cashier) })
                awaitBlockedBy(holder.pid, close)
                holder.release()

                confirmation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) shouldBe Unit
                close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).status shouldBe OK
            } finally {
                pool.shutdownNow()
            }

            receipt(request).status shouldBe "RECORDED"
            paymentsOf(folio).single().shiftId shouldBe shift
            shift(shift).countedOf("PIX") shouldBe AMOUNT
        }

    /** A sessão que segura as travas de [work] até [release]: o pid dela e a liberação. */
    private class Holder(
        val pid: Int,
        private val gate: CountDownLatch,
    ) {
        fun release() = gate.countDown()
    }

    /**
     * Roda [work] numa transação de [pool] e a segura aberta (com as travas) até [Holder.release]; devolve a sessão
     * depois de [work] terminar e o resultado da transação inteira.
     */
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

    /** Roda [block] com o ator [userId] no contexto de segurança (fora do `MockMvc`), como o `CashierShiftsApiTest`. */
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

    /** O esperado da [method] gravado na contagem do fechamento. */
    private fun JsonNode.countedOf(method: String): String =
        this["counts"].values().single { it["method"].asString() == method }["expected"].asString()

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
        const val TIMEOUT_SECONDS = ReceiptRequestFixtures.TIMEOUT_SECONDS
        const val ROUNDS = 5
    }
}
