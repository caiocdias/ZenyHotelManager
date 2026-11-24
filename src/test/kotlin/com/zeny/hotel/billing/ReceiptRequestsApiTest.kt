package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.ReceiptRequestCharges
import com.zeny.hotel.billing.application.ReceiptRequestService
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentFixtures
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancy
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.IDEMPOTENT_REPLAYED_HEADER
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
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
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * O pedido de recebimento Pix na conta (D1 a D3 da E15 do M7) contra o `FAKE_PSP` no WireMock: o `POST` com turno e
 * conta abertos grava o pedido e a cobrança sem criar `billing.payment`; as recusas (sem turno, conta encerrada, sem
 * permissão, sem provedor, forma que não é Pix); a entrada estrita; o provedor fora do ar; a leitura que só mostra o
 * copia-e-cola da cobrança ainda pagável; a trilha e o log sem o copia-e-cola.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LargeClass", "LongParameterList") // cenários de ponta a ponta; os beans que eles usam
class ReceiptRequestsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val transactions: TransactionTemplate,
    @Autowired private val service: ReceiptRequestService,
    @Autowired flyway: Flyway,
) : FakePspIntegrationTest() {
    private val owner = JdbcClient.create(flyway.configuration.dataSource)
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val receive = definition(BillingPermissions.PAYMENTS_RECEIVE)
    private val folioRead = definition(BillingPermissions.FOLIOS_READ)
    private val operate = definition(BillingPermissions.CASHIER_OPERATE)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a request with an open shift and folio creates the pending charge and no payment`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val logStart = output.all.length
            val folio = openFolio()
            val cashier = cashier()
            val shift = openShift(cashier.auth)

            val response = request(folio, cashier.auth, body())

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            val created = response.expect(201)
            response.getHeader("Location").shouldNotBeNull() shouldContain
                "/api/v1/folios/$folio/receipt-requests/${created["id"].asString()}"
            created["folioId"].asString() shouldBe folio.toString()
            created["method"].asString() shouldBe "PIX"
            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["amount"].asString() shouldBe "150.00"
            created["deposit"].asBoolean() shouldBe false
            created["requestedBy"].asString() shouldBe cashier.user.id.toString()
            created["confirmedAt"].isNull shouldBe true
            created["paymentId"].isNull shouldBe true
            val pix = created["pix"]
            pix["txid"].asString().length shouldBeInRange TXID_LENGTHS
            pix["copyAndPaste"].asString() shouldBe COPY
            pix["expiresAt"].asString().shouldNotBeNull()
            pix["chargeStatus"].asString() shouldBe "PENDING"
            pix["requestStatus"].asString() shouldBe "SENT"
            pix["held"].asBoolean() shouldBe false

            val intent = intentOf(created.uuid("id"))
            intent.purpose shouldBe "billing.folio-payment"
            intent.targetType shouldBe "billing.folio"
            intent.targetId shouldBe folio
            intent.amount shouldBe "150.00"
            intent.status shouldBe "PENDING"
            paymentRows(folio) shouldBe 0L
            val row = rowOf(created.uuid("id"))
            row.shiftId shouldBe shift
            row.requestedBy shouldBe cashier.user.id.value
            row.status shouldBe "AWAITING_PAYMENT"
            balance(folio) shouldBe "0.00"
            auditEntriesContaining(COPY) shouldBe 0L
            auditEntriesContaining(pix["txid"].asString()) shouldBe 0L
            auditActions("billing.receipt-request.request", created.uuid("id")) shouldBe 1L
            output.all.substring(logStart) shouldNotContain COPY
        }

    @Test
    fun `a deposit uses the deposit purpose`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            val created = request(folio, cashier.auth, body(deposit = true)).expect(201)

            created["deposit"].asBoolean() shouldBe true
            intentOf(created.uuid("id")).purpose shouldBe "billing.folio-deposit"
        }

    @Test
    fun `the Idempotency-Key is required and a repeat with the same key is the same response and one charge`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            request(folio, cashier.auth, body(), idempotencyKey = null).problem(400, "IDEMPOTENCY_KEY_REQUIRED")
            val key = UuidV7.generate().toString()
            val first = request(folio, cashier.auth, body(), idempotencyKey = key)
            val replay = request(folio, cashier.auth, body(), idempotencyKey = key)

            first.status shouldBe 201
            replay.getHeader(IDEMPOTENT_REPLAYED_HEADER) shouldBe "true"
            replay.getContentAsString(Charsets.UTF_8) shouldBe first.getContentAsString(Charsets.UTF_8)
            intentRows(folio) shouldBe 1L
            requestRows(folio) shouldBe 1L
            FakePspServed.total() shouldBe 1
        }

    @Test
    fun `without a shift nothing is written, a closed folio is refused, and so is a user without permission`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()

            request(folio, cashier.auth, body()).problem(422, "CASHIER_SHIFT_REQUIRED")
            requestRows(folio) shouldBe 0L
            intentRows(folio) shouldBe 0L

            openShift(cashier.auth)
            val reader = iam.createUserWith(TestGrant(folioRead, ALL))
            request(folio, asUser(reader.id.value), body()).problem(403, "PERMISSION_DENIED")

            val closing = openFolio()
            call(POST, "/api/v1/folios/$closing/close", admin).expect(200)
            request(closing, cashier.auth, body()).problem(409, "FOLIO_CLOSED")
            request(UUID.randomUUID(), cashier.auth, body()).problem(404, "FOLIO_NOT_FOUND")
            requestRows(closing) shouldBe 0L
            intentRows(closing) shouldBe 0L
            requestRows(folio) shouldBe 0L
            intentRows(folio) shouldBe 0L
        }

    @Test
    fun `without a configured pix provider the request is refused and nothing is written`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)
            jdbc.resetFakePspSettings()

            request(folio, cashier.auth, body()).problem(422, "PAYMENT_PIX_NOT_CONFIGURED")

            requestRows(folio) shouldBe 0L
            intentRows(folio) shouldBe 0L
        }

    @Test
    fun `a method that is not PIX is refused with RECEIPT_REQUEST_METHOD_NOT_SUPPORTED`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            listOf("CASH", "DEBIT_CARD", "CREDIT_CARD", "BANK_TRANSFER", "OTHER", "CITY_LEDGER").forEach { method ->
                withClue(method) {
                    request(folio, cashier.auth, body(method = method))
                        .problem(422, "RECEIPT_REQUEST_METHOD_NOT_SUPPORTED")
                }
            }
            request(folio, cashier.auth, body(method = "BITCOIN")).expect(400)
            requestRows(folio) shouldBe 0L
            intentRows(folio) shouldBe 0L
        }

    @Test
    fun `the input is strict and the problem names the field without echoing the value`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            fun refused(
                body: Map<String, Any?>,
                field: String,
                echoed: String,
            ) = withClue("$body") {
                val response = request(folio, cashier.auth, body)
                val text = response.getContentAsString(Charsets.UTF_8)
                response.status shouldBe 400
                text shouldContain "\"$field\""
                text shouldNotContain echoed
            }

            refused(body(amount = "0.00"), "amount", "valor-Marcador")
            refused(body(amount = "-1.00"), "amount", "-1.00")
            refused(body(amount = "10.001"), "amount", "10.001")
            refused(body(amount = "1000000.01"), "amount", "1000000.01")
            refused(body(amount = "dez-reais-Marcador"), "amount", "dez-reais-Marcador")
            refused(body(amount = "1e2"), "amount", "1e2")
            refused(body(amount = 150), "amount", "150.0")
            refused(body(amount = null), "amount", "nulo-Marcador")
            refused(body(expiresInMinutes = 0), "expiresInMinutes", "valor-Marcador")
            refused(body(expiresInMinutes = 10081), "expiresInMinutes", "10081")
            refused(body(expiresInMinutes = 30.5), "expiresInMinutes", "30.5")
            refused(body(expiresInMinutes = "30"), "expiresInMinutes", "\"30\"")
            refused(body(expiresInMinutes = "meia-hora-Marcador"), "expiresInMinutes", "meia-hora-Marcador")
            refused(body(deposit = "true"), "deposit", "\"true\"")
            refused(body(deposit = "sim-Marcador"), "deposit", "sim-Marcador")
            refused(body(deposit = 1), "deposit", "valor-Marcador")
            refused(body() + ("desconhecido" to "x"), "desconhecido", "x")
            request(folio, cashier.auth, body() + ("amount" to "10.00")).expect(201)
            val badFolio = call(POST, "/api/v1/folios/not-a-uuid/receipt-requests", cashier.auth, body())
            badFolio.status shouldBe 400
            val violation = billing.run { badFolio.expect(400)["errors"][0] }
            violation["field"].asString() shouldBe "folioId"
            violation["message"].asString() shouldNotContain "not-a-uuid"
            requestRows(folio) shouldBe 1L
            intentRows(folio) shouldBe 1L
        }

    @Test
    fun `the limits of the validity and the default are accepted`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            listOf(1, 10080).forEach { minutes ->
                withClue("$minutes") { request(folio, cashier.auth, body(expiresInMinutes = minutes)).expect(201) }
            }
            val withoutValidity = body().filterKeys { it != "expiresInMinutes" }
            request(folio, cashier.auth, withoutValidity).expect(201)["pix"]["expiresAt"].asString().shouldNotBeNull()
        }

    @Test
    fun `with the provider down the request is created without the copy-and-paste and the job sends it later`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)
            FakePspTestServer.server.resetMappings()
            FakePspTestServer.stubAny(SERVICE_UNAVAILABLE)

            val created = request(folio, cashier.auth, body()).expect(201)

            created["status"].asString() shouldBe "AWAITING_PAYMENT"
            created["pix"]["copyAndPaste"].isNull shouldBe true
            created["pix"]["requestStatus"].asString() shouldBe "PENDING"
            created["pix"]["chargeStatus"].asString() shouldBe "PENDING"
            val id = created.uuid("id")
            get(folio, id, admin).expect(200)["pix"]["copyAndPaste"].isNull shouldBe true

            FakePspTestServer.server.resetMappings()
            stubCreateAnyCharge()
            // O envio repetido espera o recuo (backoff) do pedido: o job só o repete quando ele vence.
            owner
                .sql(
                    "UPDATE payments.provider_request SET next_attempt_at = now() - interval '1 hour' " +
                        "WHERE payment_intent_id = :id",
                ).param("id", intentIdOf(id))
                .update()
            payments.sendPixCharge(PaymentIntentId(intentIdOf(id)))

            val read = get(folio, id, admin).expect(200)
            read["pix"]["copyAndPaste"].asString() shouldBe COPY
            read["pix"]["requestStatus"].asString() shouldBe "SENT"
        }

    @Test
    fun `a failure while sending never escapes and the reread request is returned without the copy-and-paste`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)
            val created = request(folio, cashier.auth, body()).expect(201)
            val exploding =
                object : PaymentsApi by payments {
                    override fun sendPixCharge(intentId: PaymentIntentId) = error("falha do envio Marcador-$COPY")
                }
            val charges = ReceiptRequestCharges(exploding, service)

            val view =
                charges.send(
                    com.zeny.hotel.billing
                        .ReceiptRequestId(created.uuid("id")),
                )

            view.id.value shouldBe created.uuid("id")
            output.all shouldNotContain COPY
            output.all shouldNotContain "falha do envio Marcador"
        }

    @Test
    fun `reading needs folios read, other folios do not see the request and the list filters and pages`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)
            val first = request(folio, cashier.auth, body(amount = "10.00")).expect(201).uuid("id")
            val second = request(folio, cashier.auth, body(amount = "20.00")).expect(201).uuid("id")
            val writer = iam.createUserWith(TestGrant(receive, ALL))

            get(folio, first, asUser(writer.id.value)).problem(403, "PERMISSION_DENIED")
            call(
                GET,
                "/api/v1/folios/$folio/receipt-requests",
                asUser(writer.id.value),
            ).problem(403, "PERMISSION_DENIED")
            get(other, first, admin).problem(404, "RECEIPT_REQUEST_NOT_FOUND")
            get(folio, UUID.randomUUID(), admin).problem(404, "RECEIPT_REQUEST_NOT_FOUND")
            call(GET, "/api/v1/folios/${UUID.randomUUID()}/receipt-requests", admin).problem(404, "FOLIO_NOT_FOUND")
            call(GET, "/api/v1/folios/$other/receipt-requests", admin).expect(200)["items"].size() shouldBe 0

            listAll("/api/v1/folios/$folio/receipt-requests").map { it.uuid("id") } shouldBe listOf(first, second)
            val page = call(GET, "/api/v1/folios/$folio/receipt-requests?limit=1", admin).expect(200)
            page["items"].size() shouldBe 1
            page["nextCursor"].isNull shouldBe false
            listAll("/api/v1/folios/$folio/receipt-requests?status=AWAITING_PAYMENT").size shouldBe 2
            listAll("/api/v1/folios/$folio/receipt-requests?status=UNALLOCATED").size shouldBe 0
            call(GET, "/api/v1/folios/$folio/receipt-requests?status=NOPE", admin).status shouldBe 400
            call(GET, "/api/v1/folios/$folio/receipt-requests?cursor=lixo", admin).problem(400, "INVALID_CURSOR")
            call(GET, "/api/v1/folios/not-a-uuid/receipt-requests", admin).status shouldBe 400
            call(GET, "/api/v1/folios/$folio/receipt-requests/not-a-uuid", admin).status shouldBe 400
        }

    @Test
    fun `the copy-and-paste only shows while the charge is pending and not held`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = cashier()
            openShift(cashier.auth)

            fun created() = request(folio, cashier.auth, body()).expect(201).uuid("id")

            val pending = created()
            val held = created()
            val succeeded = created()
            val expired = created()
            val failed = created()
            hold(intentIdOf(held))
            settle(
                intentIdOf(succeeded),
            ) { markSucceeded(providerReference, Instant.now(), PaymentIntentFixtures.endToEndId()) }
            settle(intentIdOf(expired)) { expire(Instant.now().plus(Duration.ofDays(1))) }
            settle(intentIdOf(failed)) { markFailed("PROVIDER_REJECTED", Instant.now()) }

            fun pix(id: UUID) = get(folio, id, admin).expect(200)["pix"]

            pix(pending)["copyAndPaste"].asString() shouldBe COPY
            assertSoftly {
                val charged =
                    mapOf(
                        held to "PENDING",
                        succeeded to "SUCCEEDED",
                        expired to "EXPIRED",
                        failed to "FAILED",
                    )
                charged.forEach { (id, status) ->
                    withClue(status) {
                        pix(id)["copyAndPaste"].isNull shouldBe true
                        pix(id)["chargeStatus"].asString() shouldBe status
                    }
                }
                pix(held)["held"].asBoolean() shouldBe true
                pix(pending)["held"].asBoolean() shouldBe false
            }
            listAll("/api/v1/folios/$folio/receipt-requests")
                .filter { it.uuid("id") != pending }
                .forEach { it["pix"]["copyAndPaste"].isNull shouldBe true }
        }

    // --- Apoio -------------------------------------------------------------------------------------

    private data class IntentRow(
        val purpose: String,
        val targetType: String,
        val targetId: UUID,
        val amount: String,
        val status: String,
    )

    private data class RequestRow(
        val shiftId: UUID,
        val requestedBy: UUID,
        val status: String,
    )

    private inner class Operator(
        val user: com.zeny.hotel.iam.TestUser,
    ) {
        val auth: RequestPostProcessor get() = asUser(user.id.value)
    }

    private fun cashier(): Operator =
        Operator(iam.createUserWith(TestGrant(receive, ALL), TestGrant(folioRead, ALL), TestGrant(operate, ALL)))

    private fun body(
        method: Any? = "PIX",
        amount: Any? = "150.00",
        deposit: Any? = false,
        expiresInMinutes: Any? = 30,
    ): Map<String, Any?> =
        mapOf("method" to method, "amount" to amount, "deposit" to deposit, "expiresInMinutes" to expiresInMinutes)

    private fun request(
        folio: UUID,
        auth: RequestPostProcessor,
        body: Map<String, Any?>,
        idempotencyKey: String? = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/folios/$folio/receipt-requests", auth, body, idempotencyKey = idempotencyKey)

    private fun get(
        folio: UUID,
        id: UUID,
        auth: RequestPostProcessor,
    ): MockHttpServletResponse = billing.call(GET, "/api/v1/folios/$folio/receipt-requests/$id", auth)

    private fun MockHttpServletResponse.expect(status: Int): JsonNode = with(billing) { expect(status) }

    private fun MockHttpServletResponse.problem(
        status: Int,
        code: String,
    ): JsonNode = with(billing) { problem(status, code) }

    private fun JsonNode.uuid(field: String): UUID = UUID.fromString(this[field].asString())

    private fun openFolio(): UUID = billing.openFolio()

    private fun openShift(auth: RequestPostProcessor): UUID = billing.openShift(auth)

    private fun listAll(path: String): List<JsonNode> = billing.listAll(path)

    private fun balance(folio: UUID): String = billing.balance(folio)

    /** Uma cobrança que o `FAKE_PSP` aceita para qualquer `txid`, com o copia-e-cola [COPY]. */
    private fun stubCreateAnyCharge() {
        val body =
            FakePspTestServer
                .charge(TXID_TEMPLATE, "ATIVA", "150.00")
                .replace("00020126-copia-e-cola", COPY)
        FakePspTestServer.server.stubFor(
            put(urlPathMatching("${FakePspTestServer.BASE_PATH}/cob/.+"))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .willReturn(
                    aResponse()
                        .withStatus(CREATED)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody(body),
                ),
        )
    }

    private fun intentIdOf(request: UUID): UUID =
        jdbc
            .sql("SELECT payment_intent_id FROM billing.receipt_request WHERE id = :id")
            .param("id", request)
            .query(UUID::class.java)
            .single()

    private fun intentOf(request: UUID): IntentRow =
        jdbc
            .sql(
                "SELECT purpose, target_type, target_id, amount, status FROM payments.payment_intent WHERE id = :id",
            ).param("id", intentIdOf(request))
            .query { rs, _ ->
                IntentRow(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getObject(3, UUID::class.java),
                    rs.getBigDecimal(4).toPlainString(),
                    rs.getString(5),
                )
            }.single()

    private fun rowOf(request: UUID): RequestRow =
        jdbc
            .sql("SELECT requested_shift_id, requested_by, status FROM billing.receipt_request WHERE id = :id")
            .param("id", request)
            .query {
                rs,
                _,
                ->
                RequestRow(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3))
            }.single()

    private fun paymentRows(folio: UUID): Long =
        count("SELECT count(*) FROM billing.payment WHERE folio_id = :id", folio)

    private fun intentRows(folio: UUID): Long =
        count("SELECT count(*) FROM payments.payment_intent WHERE target_id = :id", folio)

    private fun requestRows(folio: UUID): Long =
        count("SELECT count(*) FROM billing.receipt_request WHERE folio_id = :id", folio)

    private fun count(
        sql: String,
        id: UUID,
    ): Long =
        jdbc
            .sql(sql)
            .param("id", id)
            .query(Long::class.java)
            .single()

    private fun auditEntriesContaining(text: String): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE CAST(before_state AS text) LIKE :text " +
                    "OR CAST(after_state AS text) LIKE :text",
            ).param("text", "%$text%")
            .query(Long::class.java)
            .single()

    private fun auditActions(
        action: String,
        entityId: UUID,
    ): Long =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id = :entity")
            .param("action", action)
            .param("entity", entityId.toString())
            .query(Long::class.java)
            .single()

    private fun settle(
        id: UUID,
        change: com.zeny.hotel.payments.domain.PaymentIntent.() -> Unit,
    ) {
        transactions.execute {
            checkNotNull(intents.intentForUpdate(PaymentIntentId(id))).change()
            intents.flush()
        }
    }

    /** Segura a intenção pendente por uma divergência (valor diferente do cobrado). */
    private fun hold(id: UUID) {
        transactions.executeWithoutResult {
            discrepancies.add(
                ConfirmationDiscrepancy.of(
                    PaymentIntentId(id),
                    ConfirmationDiscrepancyKind.AMOUNT_MISMATCH,
                    Money.of("149.00"),
                    PaymentIntentFixtures.endToEndId(),
                    Instant.now(),
                ),
            )
        }
    }

    private companion object {
        const val COPY = "00020126580014BR.GOV.BCB.PIX0136Marcador-copia-7741"
        const val TXID_TEMPLATE = "{{request.pathSegments.[3]}}"
        val TXID_LENGTHS = 26..35
        const val CREATED = 201
        const val SERVICE_UNAVAILABLE = 503
    }
}
