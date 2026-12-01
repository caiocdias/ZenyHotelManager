package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentRefundFailed
import com.zeny.hotel.payments.PaymentRefunded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador ao estorno do cartão TEF pela conta (E25 do M7): o `card-result` do estorno visto por quem não
 * devia reportar (o solicitante de outro pedido), com valor diferente, com o terminal e o NSU da venda original, com
 * um segundo aprovado por outro NSU depois do registrado, sem `Idempotency-Key` ou com corpo ilegível; depois de uma
 * recusa, um pedido novo do mesmo recebimento funciona de ponta a ponta; e dois pedidos simultâneos do mesmo
 * recebimento TEF deixam só um estorno. O PAN e as sequências longas de dígitos nos campos do reporte são recusados
 * sem eco, e o NSU e a autorização não aparecem na resposta, na trilha, no `detail` de erro nem no log.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension::class)
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP", CARD_PROVIDER_FAKE_PSP])
@Suppress("LongParameterList", "TooManyFunctions") // os beans do fluxo de ponta a ponta; um ataque por teste
class TefRefundAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired clock: MutableClock,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired listener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val results = RefundResultFixtures(refunds, jdbc, provider, listeners)
    private val billing get() = refunds.billing
    private val total = ReceiptRequestFixtures.AMOUNT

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
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    private fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    private class Sale(
        val folio: UUID,
        val payment: UUID,
        val terminal: String,
        val nsu: String,
    )

    /** Uma conta com uma venda TEF de [total] aprovada no terminal [terminal] e registrada. */
    private fun tefSale(terminal: String = "T-01"): Sale {
        val folio = billing.openFolio()
        val payer = receipts.cashier()
        billing.openShift(payer.auth)
        val nsu = newNsu()
        val request =
            with(billing) {
                call(
                    POST,
                    "/api/v1/folios/$folio/receipt-requests",
                    payer.auth,
                    mapOf("method" to "CREDIT_CARD", "amount" to total, "card" to mapOf("mode" to "TEF")),
                ).expect(201).uuid("id")
            }
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$request/card-result",
                payer.auth,
                mapOf("terminalId" to terminal, "nsu" to nsu, "amount" to total, "approved" to true),
            ).expect(200)
        }
        receipts.awaitListener(receipts.intentOf(request)) shouldBe "COMPLETED"
        return Sale(folio, receipts.paymentsOf(folio).single().id, terminal, nsu)
    }

    private fun approved(
        nsu: String = newNsu(),
        amount: String = total,
        terminal: String = "T-02",
    ): Map<String, Any?> = mapOf("terminalId" to terminal, "nsu" to nsu, "amount" to amount, "approved" to true)

    private fun declined(): Map<String, Any?> =
        mapOf("terminalId" to "T-02", "amount" to total, "approved" to false, "declineCode" to "51")

    private fun cardResult(
        folio: UUID,
        request: Any,
        auth: RequestPostProcessor,
        body: Any?,
        key: String? = UUID.randomUUID().toString(),
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/folios/$folio/refund-requests/$request/card-result", auth, body, key)

    /** O pedido do estorno TEF de [sale] feito por [who] (sem a permissão) com a aprovação de um superior. */
    private fun approvedRequest(
        sale: Sale,
        who: RefundRequestFixtures.Requester,
    ): UUID {
        val required =
            with(billing) {
                refunds.request(sale.folio, sale.payment, total, who.auth).problem(403, "APPROVAL_REQUIRED")
            }
        val token =
            with(billing) { refunds.approve(who, required, refunds.approver()).expect(201)["approvalToken"].asString() }
        val response = refunds.request(sale.folio, sale.payment, total, who.auth, token)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
        return with(billing) { response.expect(201).uuid("id") }
    }

    @Test
    fun `the requester of another TEF refund without the permission is 403 and reports nothing`() {
        val first = tefSale()
        val second = tefSale()
        val alice = refunds.clerk()
        val bob = refunds.clerk()
        approvedRequest(first, alice)
        val bobs = approvedRequest(second, bob)

        // Alice pediu (com aprovação) um estorno, não o de Bob: a exceção do solicitante não vale para outro pedido.
        with(billing) { cardResult(second.folio, bobs, alice.auth, approved()).problem(403, "PERMISSION_DENIED") }

        reports(bobs) shouldBe 0L
        results.row(bobs).status shouldBe "AWAITING_REFUND"
    }

    @Test
    fun `a report with an amount other than the refund is 422 CARD_AMOUNT_MISMATCH and records nothing`() {
        val sale = tefSale()
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)

        with(billing) {
            cardResult(sale.folio, request, manager.auth, approved(amount = "149.99"))
                .problem(422, "CARD_AMOUNT_MISMATCH")
        }

        reports(request) shouldBe 0L
        results.row(request).status shouldBe "AWAITING_REFUND"
        refundStatus(request) shouldBe "REQUESTED"
        results.refundLines(sale.folio).size shouldBe 0
    }

    @Test
    fun `the terminal and NSU of the original sale reported as the refund is 409 CARD_REPORT_CONFLICT`() {
        val sale = tefSale(terminal = "t-01")
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)

        // O mesmo par da venda (o terminal em maiúsculas, como é guardado): uma operação só (E19).
        with(billing) {
            cardResult(sale.folio, request, manager.auth, approved(nsu = sale.nsu, terminal = "T-01"))
                .problem(409, "CARD_REPORT_CONFLICT")
        }

        reports(request) shouldBe 0L
        refundStatus(request) shouldBe "REQUESTED"
        results.refundLines(sale.folio).size shouldBe 0
    }

    @Test
    fun `a second approved report by another NSU after the recorded one is a discrepancy without a second line`() {
        val sale = tefSale()
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)
        with(billing) { cardResult(sale.folio, request, manager.auth, approved()).expect(200)["outcome"].asString() }
            .shouldBe("RECORDED")
        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"

        val second = cardResult(sale.folio, request, manager.auth, approved())

        with(billing) { second.expect(200)["outcome"].asString() } shouldBe "DISCREPANCY"
        results.row(request).status shouldBe "RECORDED"
        results.refundLines(sale.folio).size shouldBe 1
        refundedEvents(request) shouldBe 1L
    }

    @Test
    fun `a declined report repeated after the failure stays declined and a new request is refunded end to end`() {
        val sale = tefSale()
        val manager = refunds.manager()
        val first = results.ask(sale.folio, sale.payment, total, manager)
        with(billing) { cardResult(sale.folio, first, manager.auth, declined()).expect(200)["outcome"].asString() }
            .shouldBe("DECLINED")
        results.awaitListener(PaymentRefundFailed::class.java, results.refundIdOf(first)) shouldBe "COMPLETED"

        val again = cardResult(sale.folio, first, manager.auth, declined())
        with(billing) { again.expect(200)["outcome"].asString() } shouldBe "DECLINED"

        // O valor voltou ao reembolsável: um pedido novo (o estorno é só total) passa e o aprovado vira uma linha.
        val second = results.ask(sale.folio, sale.payment, total, manager)
        val response = cardResult(sale.folio, second, manager.auth, approved())

        with(billing) { response.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(second)) shouldBe "COMPLETED"
        results.row(first).status shouldBe "FAILED"
        results.row(second).status shouldBe "RECORDED"
        results.refundLines(sale.folio).size shouldBe 1
        results.view(sale.folio, sale.payment)["refundableAmount"].asString() shouldBe "0.00"
    }

    @Test
    fun `a report without an Idempotency-Key or with an unreadable body is 400 and reports nothing`() {
        val sale = tefSale()
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)

        with(billing) {
            cardResult(sale.folio, request, manager.auth, approved(), key = null)
                .problem(400, "IDEMPOTENCY_KEY_REQUIRED")
            cardResult(sale.folio, request, manager.auth, approved() - "terminalId").problem(400, "VALIDATION_FAILED")
            cardResult(sale.folio, request, manager.auth, approved(amount = "-150.00")).status shouldBeIn
                listOf(400, 422)
            cardResult(sale.folio, request, manager.auth, approved() + ("approved" to "yes")).status shouldBe 400
        }

        reports(request) shouldBe 0L
        refundStatus(request) shouldBe "REQUESTED"
    }

    @Test
    fun `two simultaneous refund requests of the same TEF sale leave exactly one refund`() {
        repeat(ROUNDS) { round ->
            withClue("rodada $round") {
                val sale = tefSale()
                val one = refunds.manager()
                val two = refunds.manager()
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                val responses =
                    try {
                        listOf(one, two)
                            .map { who ->
                                pool.submit(
                                    Callable {
                                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        refunds.request(sale.folio, sale.payment, total, who.auth)
                                    },
                                )
                            }.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                    } finally {
                        pool.shutdownNow()
                    }

                val statuses = responses.map { it.status }.sorted()
                withClue(responses.map { it.getContentAsString(Charsets.UTF_8) }) {
                    statuses.first() shouldBeIn listOf(201)
                    statuses.last() shouldBeIn listOf(409, 422)
                }
                refunds.requestRows(sale.folio) shouldBe 1L
                refunds.refundRows(sale.payment) shouldBe 1L
            }
        }
    }

    @Test
    fun `a card number or a long digit run in any report field is 400, never echoed nor recorded`() {
        val sale = tefSale()
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)
        val hostile = listOf("4111111111111111", "4111 1111 1111 1111", "4111-1111-1111-1111", "12345678901234567890")
        val accepted = mutableListOf<String>()
        val echoed = mutableListOf<String>()

        listOf("terminalId", "acquirer", "nsu", "authorizationCode", "brand").forEach { field ->
            hostile.forEach { value ->
                val response = cardResult(sale.folio, request, manager.auth, approved() + (field to value))
                val body = response.getContentAsString(Charsets.UTF_8)
                if (response.status != 400) accepted += "$field=$value -> ${response.status}"
                if (body.contains("4111") || body.contains("1234567890")) echoed += "$field=$value"
            }
        }

        withClue("aceitos: $accepted") { accepted shouldBe emptyList() }
        withClue("ecoados: $echoed") { echoed shouldBe emptyList() }
        reports(request) shouldBe 0L
        refundStatus(request) shouldBe "REQUESTED"
    }

    @Test
    fun `the refund NSU and authorization never leak in the response, the trail, an error detail or the log`(
        output: CapturedOutput,
    ) {
        val sale = tefSale()
        val manager = refunds.manager()
        val request = results.ask(sale.folio, sale.payment, total, manager)
        val nsu = newNsu()
        val code = "AUTH${(1..AUTH_DIGITS).map { ('0'..'9').random() }.joinToString("")}"
        val body = approved(nsu = nsu) + ("authorizationCode" to code)

        val recorded = cardResult(sale.folio, request, manager.auth, body)
        val conflict = cardResult(sale.folio, request, manager.auth, body + ("amount" to "149.99"))

        with(billing) { recorded.expect(200)["outcome"].asString() } shouldBe "RECORDED"
        with(billing) { conflict.problem(409, "CARD_REPORT_CONFLICT") }
        results.awaitListener(PaymentRefunded::class.java, results.refundIdOf(request)) shouldBe "COMPLETED"
        listOf(recorded, conflict).forEach { response ->
            response.getContentAsString(Charsets.UTF_8).let {
                it shouldNotContain nsu
                it shouldNotContain code
            }
        }
        trailText(results.refundIdOf(request), request).let {
            withClue("a trilha do reporte existe") { it.contains("payments.refund.card-report") shouldBe true }
            it shouldNotContain nsu
            it shouldNotContain code
        }
        output.all shouldNotContain nsu
        output.all shouldNotContain code
    }

    private fun reports(request: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.tef_refund_report WHERE refund_id = :id")
            .param("id", results.refundIdOf(request))
            .query(Long::class.java)
            .single()

    private fun refundStatus(request: UUID): String =
        jdbc
            .sql("SELECT status FROM payments.refund WHERE id = :id")
            .param("id", results.refundIdOf(request))
            .query(String::class.java)
            .single()

    private fun refundedEvents(request: UUID): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM shared.event_publication " +
                    "WHERE event_type = :type AND serialized_event LIKE :refund",
            ).param("type", PaymentRefunded::class.java.name)
            .param("refund", "%${results.refundIdOf(request)}%")
            .query(Long::class.java)
            .single()

    /** Todo o texto da trilha que cita a devolução ou o pedido (incluindo retratos e metadados). */
    private fun trailText(
        refund: UUID,
        request: UUID,
    ): String =
        jdbc
            .sql(
                "SELECT coalesce(string_agg(e::text, ' '), '') FROM audit.audit_entry e " +
                    "WHERE e::text LIKE :refund OR e::text LIKE :request",
            ).param("refund", "%$refund%")
            .param("request", "%$request%")
            .query(String::class.java)
            .single()

    private companion object {
        const val NSU_LENGTH = 14
        const val ROUNDS = 3
        const val AUTH_DIGITS = 6
        const val TIMEOUT_SECONDS = 30L
    }
}
