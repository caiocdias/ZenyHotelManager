package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.payments.FakePspIntegrationTest.Companion.FAKE_PSP
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentSucceeded
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.PixChargeTestFixtures
import com.zeny.hotel.payments.pixWebhook
import com.zeny.hotel.payments.pixWebhookBody
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.awaitility.Awaitility.await
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.util.AopTestUtils
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Apoio dos testes do registro e da alocação dos pedidos de recebimento (Task 2 da E15 do M7): pede a cobrança pela API
 * contra o `FAKE_PSP` (WireMock), confirma pelo webhook ou pelo job de polling, espera o `PaymentSucceededListener`
 * assíncrono e lê o pedido, os pagamentos e o turno no banco. As chamadas diretas ao listener vão sem o proxy (o
 * `@ApplicationModuleListener` é assíncrono), para a falha aparecer no teste.
 */
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um passo por cenário
class ReceiptRequestFixtures(
    private val iam: IamTestSupport,
    private val mockMvc: MockMvc,
    jsonMapper: JsonMapper,
    private val jdbc: JdbcClient,
    private val payments: PaymentsApi,
    clock: MutableClock,
    listener: PaymentSucceededListener,
) {
    val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    val charges = PixChargeTestFixtures(payments, jdbc, clock)

    /** O listener sem o proxy assíncrono: roda na thread do teste, e a exceção aparece. */
    val listener: PaymentSucceededListener = AopTestUtils.getTargetObject(listener)

    private val receive = definition(BillingPermissions.PAYMENTS_RECEIVE)
    private val folioRead = definition(BillingPermissions.FOLIOS_READ)
    private val operate = definition(BillingPermissions.CASHIER_OPERATE)

    /** Um operador de caixa da recepção: recebe, lê as contas e opera o próprio turno. */
    inner class Operator(
        val user: TestUser,
    ) {
        val auth: RequestPostProcessor get() = asUser(user.id.value)
        val id: UUID get() = user.id.value
    }

    data class ReceiptRow(
        val status: String,
        val paymentId: UUID?,
        val confirmedAt: Instant?,
    )

    data class PaymentRow(
        val id: UUID,
        val method: String,
        val amount: String,
        val deposit: Boolean,
        val shiftId: UUID,
        val receivedBy: UUID,
        val intentId: UUID?,
    )

    fun cashier(): Operator =
        Operator(iam.createUserWith(TestGrant(receive, ALL), TestGrant(folioRead, ALL), TestGrant(operate, ALL)))

    /** Uma cobrança que o `FAKE_PSP` aceita para qualquer `txid` (o `PUT /cob/{txid}`). */
    fun stubCreateAnyCharge() {
        val body = FakePspTestServer.charge(TXID_TEMPLATE, "ATIVA", AMOUNT)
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

    /** Pede, como [operator], o recebimento Pix de [AMOUNT] na conta [folio]; devolve o id do pedido. */
    fun request(
        folio: UUID,
        operator: Operator,
        deposit: Boolean = false,
    ): UUID =
        with(billing) {
            val response =
                call(
                    POST,
                    "/api/v1/folios/$folio/receipt-requests",
                    operator.auth,
                    mapOf("method" to "PIX", "amount" to AMOUNT, "deposit" to deposit),
                )
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            response.expect(CREATED).uuid("id")
        }

    fun intentOf(request: UUID): UUID =
        jdbc
            .sql("SELECT payment_intent_id FROM billing.receipt_request WHERE id = :id")
            .param("id", request)
            .query(UUID::class.java)
            .single()

    fun txidOf(request: UUID): String = payments.pixCharge(PaymentIntentId(intentOf(request))).shouldNotBeNull().txid

    /** A cobrança do pedido [request] paga no `FAKE_PSP` e avisada pelo webhook (verificação síncrona no teste). */
    fun confirmByWebhook(
        request: UUID,
        secret: String,
    ): String {
        val txid = txidOf(request)
        charges.stubPaid(txid)
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody(txid)).status shouldBe NO_CONTENT
        return awaitListener(intentOf(request))
    }

    /** O evento que o `payments` publica quando a cobrança do pedido [request] é confirmada. */
    fun eventOf(
        request: UUID,
        amount: String = AMOUNT,
    ): PaymentSucceeded {
        val (folio, deposit) =
            jdbc
                .sql("SELECT folio_id, deposit FROM billing.receipt_request WHERE id = :id")
                .param("id", request)
                .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getBoolean(2) }
                .single()
        return PaymentSucceeded(
            intentOf(request),
            if (deposit) "billing.folio-deposit" else "billing.folio-payment",
            "billing.folio",
            folio,
            Money.of(amount),
            FAKE_PSP.value,
            null,
            Instant.now().truncatedTo(ChronoUnit.MICROS),
        )
    }

    /** Espera a publicação do `PaymentSucceeded` da intenção [intent] terminar (concluída ou falha); a situação. */
    fun awaitListener(intent: UUID): String {
        var status: String? = null
        await().atMost(Duration.ofSeconds(TIMEOUT_SECONDS)).until {
            jdbc
                .sql(
                    "SELECT status FROM shared.event_publication " +
                        "WHERE event_type = :type AND serialized_event LIKE :intent",
                ).param("type", PaymentSucceeded::class.java.name)
                .param("intent", "%$intent%")
                .query(String::class.java)
                .list()
                .singleOrNull()
                ?.takeIf { it == "COMPLETED" || it == "FAILED" }
                ?.also { status = it } != null
        }
        return checkNotNull(status)
    }

    fun receipt(request: UUID): ReceiptRow =
        jdbc
            .sql("SELECT status, payment_id, confirmed_at FROM billing.receipt_request WHERE id = :id")
            .param("id", request)
            .query { rs, _ ->
                ReceiptRow(
                    rs.getString(1),
                    rs.getObject(2, UUID::class.java),
                    rs.getObject(3, OffsetDateTime::class.java)?.toInstant(),
                )
            }.single()

    fun paymentsOf(folio: UUID): List<PaymentRow> =
        jdbc
            .sql(
                "SELECT id, method, amount, deposit, cashier_shift_id, received_by, payment_intent_id " +
                    "FROM billing.payment WHERE folio_id = :id ORDER BY received_at, id",
            ).param("id", folio)
            .query { rs, _ ->
                PaymentRow(
                    rs.getObject(1, UUID::class.java),
                    rs.getString(2),
                    rs.getBigDecimal(3).toPlainString(),
                    rs.getBoolean(4),
                    rs.getObject(5, UUID::class.java),
                    rs.getObject(6, UUID::class.java),
                    rs.getObject(7, UUID::class.java),
                )
            }.list()

    fun paymentsOfIntent(intent: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.payment WHERE payment_intent_id = :id")
            .param("id", intent)
            .query(Long::class.java)
            .single()

    /** O turno como quem confere os turnos o vê (o esperado sempre visível). */
    fun shift(id: UUID): JsonNode = with(billing) { call(GET, "/api/v1/cashier-shifts/$id", admin).expect(OK) }

    /** O esperado da [method] no turno lido (zero sem registro). */
    fun JsonNode.expectedOf(method: String): String =
        this["expected"]
            .values()
            .singleOrNull { it["method"].asString() == method }
            ?.get("expected")
            ?.asString() ?: "0.00"

    /** Fecha o turno [id] como [operator], com a contagem declarada zerada. */
    fun closeShift(
        id: UUID,
        operator: Operator,
    ): MockHttpServletResponse =
        billing.call(POST, "/api/v1/cashier-shifts/$id/close", operator.auth, mapOf("counts" to emptyList<Any>()))

    fun allocate(
        folio: UUID,
        request: Any,
        auth: RequestPostProcessor,
        idempotencyKey: String? = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/receipt-requests/$request/allocate",
            auth,
            idempotencyKey = idempotencyKey,
        )

    fun auditActions(
        action: String,
        entityId: UUID,
    ): Long =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id = :entity")
            .param("action", action)
            .param("entity", entityId.toString())
            .query(Long::class.java)
            .single()

    companion object {
        const val AMOUNT = "150.00"
        const val OK = 200
        const val CREATED = 201
        const val NO_CONTENT = 204
        const val TIMEOUT_SECONDS = 30L
        private const val TXID_TEMPLATE = "{{request.pathSegments.[3]}}"
    }
}
