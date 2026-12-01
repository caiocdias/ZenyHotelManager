package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardPaymentsTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataque do testador à caução integrada na conta (E04 do M7), nos `Riscos:` do plano: a autorização da captura e da
 * liberação, o `{id}` de outra conta no `release-result` e na lista, a captura com a conta encerrada, com a
 * pré-autorização ainda pendente, com valor inválido e repetida pela mesma chave, a guarda de PAN nos outros campos do
 * reporte TEF e na liberação, e nada de NSU, autorização, bandeira ou 4 últimos na trilha nem no log.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por comportamento
class CardAuthorizationRequestAttackTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val terminal = CardPaymentsTestSupport(payments, jdbc)

    private fun reader(): RequestPostProcessor =
        asUser(
            iam
                .createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                ).id.value,
        )

    private fun requested(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): UUID =
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/card-authorization-requests",
                operator.auth,
                mapOf("amount" to "500.00", "card" to mapOf("mode" to "TEF")),
            ).expect(201).uuid("id")
        }

    private fun authorized(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): UUID {
        val id = requested(folio, operator)
        payments.reportCardAuthorizationResult(
            CardAuthorizationId(authorizationOf(id)),
            terminal.approved(amount = "500.00", terminal = "T-01"),
        )
        return id
    }

    private fun authorizationOf(id: UUID): UUID =
        jdbc
            .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id)
            .query(UUID::class.java)
            .single()

    private fun capture(
        folio: UUID,
        id: UUID,
        auth: RequestPostProcessor,
        amount: Any?,
        key: String = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
            auth,
            mapOf("amount" to amount),
            key,
        )

    @Suppress("LongParameterList") // um campo do reporte muda por cenário
    private fun report(
        folio: UUID,
        id: UUID,
        auth: RequestPostProcessor,
        path: String = "card-result",
        nsu: String = UuidV7.generate().toString().takeLast(12),
        authorizationCode: String = "PRE123",
        terminalId: String = "T-01",
        acquirer: String = "STONE",
        approved: Boolean = true,
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/$path",
            auth,
            mapOf(
                "terminalId" to terminalId,
                "acquirer" to acquirer,
                "nsu" to nsu,
                "authorizationCode" to authorizationCode,
                "brand" to "VISA",
                "last4" to "1234",
                "amount" to "500.00",
                "approved" to approved,
            ),
        )

    private fun read(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ) = with(billing) { call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator.auth).expect(200) }

    private fun receiptRequestRows(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private fun reportRows(): Long =
        jdbc.sql("SELECT count(*) FROM payments.card_authorization_report").query(Long::class.java).single()

    private fun captureIntentOf(id: UUID) =
        payments.cardAuthorization(CardAuthorizationId(authorizationOf(id)))?.captureIntentId

    private fun auditEntriesContaining(text: String): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE CAST(before_state AS text) LIKE :text " +
                    "OR CAST(after_state AS text) LIKE :text",
            ).param("text", "%$text%")
            .query(Long::class.java)
            .single()

    private fun auditStatesOf(entity: UUID): List<String> =
        jdbc
            .sql(
                "SELECT coalesce(CAST(before_state AS text), '') || ' ' || coalesce(CAST(after_state AS text), '') " +
                    "FROM audit.audit_entry WHERE entity_id = :entity " +
                    "AND action LIKE 'billing.card-authorization-request.%'",
            ).param("entity", entity.toString())
            .query { rs, _ -> rs.getString(1).orEmpty() }
            .list()

    @Test
    fun `a capture without the receive permission is 403 and never reaches payments`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)

            capture(folio, id, reader(), "300.00").problem(403, "PERMISSION_DENIED")

            receiptRequestRows(folio) shouldBe 0L
            captureIntentOf(id) shouldBe null
            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `a release without the receive permission is 403 and never reaches payments`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = authorized(folio, cashier)

            call(POST, "/api/v1/folios/$folio/card-authorization-requests/$id/release", reader())
                .problem(403, "PERMISSION_DENIED")

            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `a TEF release report through another folio is 404 and reports nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = receipts.cashier()
            val id = authorized(folio, cashier)
            val before = reportRows()

            report(other, id, cashier.auth, path = "release-result")
                .problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")

            reportRows() shouldBe before
            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `the list of another folio never shows the requests of this folio`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = receipts.cashier()
            requested(folio, cashier)

            val page = call(GET, "/api/v1/folios/$other/card-authorization-requests", cashier.auth).expect(200)

            page["items"].size() shouldBe 0
        }

    @Test
    fun `a capture on a closed folio is FOLIO_CLOSED and stores nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = requested(folio, cashier)
            payments.reportCardAuthorizationResult(
                CardAuthorizationId(authorizationOf(id)),
                terminal.declined(amount = "500.00"),
            )
            call(POST, "/api/v1/folios/$folio/close", admin).expect(200)

            capture(folio, id, cashier.auth, "300.00").problem(409, "FOLIO_CLOSED")

            receiptRequestRows(folio) shouldBe 0L
            captureIntentOf(id) shouldBe null
        }

    @Test
    fun `a capture of a still pending authorization is CARD_AUTHORIZATION_NOT_ACTIVE and stores nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = requested(folio, cashier)

            capture(folio, id, cashier.auth, "300.00").problem(409, "CARD_AUTHORIZATION_NOT_ACTIVE")

            receiptRequestRows(folio) shouldBe 0L
            read(folio, id, cashier)["status"].asString() shouldBe "PENDING"
        }

    @Test
    fun `a capture of zero, negative or three decimals is refused and stores nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)

            for (amount in listOf("0.00", "-1.00", "1.001", "abc", null)) {
                val response = capture(folio, id, cashier.auth, amount)
                withClue("amount=$amount: ${response.getContentAsString(Charsets.UTF_8)}") {
                    response.status shouldBe
                        400
                }
            }

            receiptRequestRows(folio) shouldBe 0L
            captureIntentOf(id) shouldBe null
        }

    @Test
    fun `a capture replayed with the same key creates one receipt request`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)
            val key = UuidV7.generate().toString()

            val first = capture(folio, id, cashier.auth, "300.00", key).expect(201).uuid("id")
            val second = capture(folio, id, cashier.auth, "300.00", key)

            withClue(second.getContentAsString(Charsets.UTF_8)) { second.status shouldBe 201 }
            second.expect(201).uuid("id") shouldBe first
            receiptRequestRows(folio) shouldBe 1L
        }

    @Test
    fun `a card number in the authorization code, terminal or acquirer of a TEF report is refused without echo`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)
            val before = reportRows()
            val pan = "5555555555554444"

            listOf(
                report(folio, id, cashier.auth, authorizationCode = pan),
                report(folio, id, cashier.auth, terminalId = pan),
                report(folio, id, cashier.auth, acquirer = pan),
                report(folio, id, cashier.auth, nsu = "5555 5555 5555 4444"),
            ).forEachIndexed { index, response ->
                withClue("caso $index: ${response.getContentAsString(Charsets.UTF_8)}") {
                    response.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
                    response.getContentAsString(Charsets.UTF_8) shouldNotContain pan
                }
            }

            reportRows() shouldBe before
            read(folio, id, cashier)["status"].asString() shouldBe "PENDING"
            output.all shouldNotContain pan
        }

    @Test
    fun `a card number in the NSU of a TEF release report is refused without echo and releases nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = authorized(folio, cashier)
            val before = reportRows()

            val response = report(folio, id, cashier.auth, path = "release-result", nsu = "4111111111111111")

            response.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            response.getContentAsString(Charsets.UTF_8) shouldNotContain "4111111111111111"
            reportRows() shouldBe before
            read(folio, id, cashier)["status"].asString() shouldBe "AUTHORIZED"
        }

    @Test
    fun `the trail and the log of the integrated deposit never carry the NSU, the authorization or the card`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = requested(folio, cashier)
            val nsu =
                "ZQNSU" +
                    UuidV7
                        .generate()
                        .toString()
                        .takeLast(8)
                        .uppercase()
            val code =
                "ZQA" +
                    UuidV7
                        .generate()
                        .toString()
                        .takeLast(3)
                        .uppercase()

            report(
                folio,
                id,
                cashier.auth,
                nsu = nsu,
                authorizationCode = code,
            ).expect(200)["outcome"].asString() shouldBe
                "RECORDED"
            capture(folio, id, cashier.auth, "300.00").expect(201)

            val states = auditStatesOf(id)
            withClue("trilha do pedido de caução") { states.size.toLong() shouldBeGreaterThan 0L }
            states.forEach { state ->
                withClue(state) {
                    state shouldNotContain nsu
                    state shouldNotContain code
                    state shouldNotContain "VISA"
                    state shouldNotContain "\"last4\""
                    state shouldNotContain "\"brand\""
                }
            }
            auditEntriesContaining(nsu) shouldBe 0L
            auditEntriesContaining(code) shouldBe 0L
            output.all shouldNotContain nsu
            output.all shouldNotContain code
        }

    @Test
    fun `two simultaneous captures leave one receipt request and one CARD_CAPTURE_IN_PROGRESS`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val id = authorized(folio, cashier)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)

            val responses =
                try {
                    val futures =
                        listOf("300.00", "200.00").map { amount ->
                            pool.submit<MockHttpServletResponse> {
                                start.await()
                                capture(folio, id, cashier.auth, amount)
                            }
                        }
                    start.countDown()
                    futures.map { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }

            val statuses = responses.map { it.status }.sorted()
            withClue(responses.map { it.getContentAsString(Charsets.UTF_8) }) { statuses shouldBe listOf(201, 409) }
            responses.single { it.status == 409 }.problem(409, "CARD_CAPTURE_IN_PROGRESS")
            receiptRequestRows(folio) shouldBe 1L
            val created = responses.single { it.status == 201 }.expect(201).uuid("id")
            read(folio, id, cashier)["captureReceiptRequestId"].asString() shouldBe created.toString()
        }

    private companion object {
        const val TIMEOUT_SECONDS = 30L
    }
}
