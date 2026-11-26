package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.iam.TestUser
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.shared.LimitValue
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.asUser
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Apoio dos testes do pedido de reembolso integrado (E17 do M7): quem pede (com ou sem a permissão de reembolsar, em
 * sessão fixa para o token de aprovação), o recebimento Pix confirmado pelo `FAKE_PSP`, o `PUT` da devolução no
 * WireMock, a chamada da API e as contagens no banco.
 */
@Suppress("TooManyFunctions") // um passo por cenário
class RefundRequestFixtures(
    private val iam: IamTestSupport,
    private val jdbc: JdbcClient,
    val receipts: ReceiptRequestFixtures,
) {
    val billing: BillingTestSupport get() = receipts.billing

    private val refund = definition(BillingPermissions.PAYMENTS_REFUND)
    private val folioRead = definition(BillingPermissions.FOLIOS_READ)
    private val operate = definition(BillingPermissions.CASHIER_OPERATE)

    /** Quem pede o reembolso, numa sessão fixa (o token de aprovação fica vinculado a ela). */
    class Requester(
        val user: TestUser,
        val sessionId: UUID = UuidV7.generate(),
    ) {
        val auth: RequestPostProcessor get() = asUser(user.id.value, sessionId)
    }

    class Approver(
        val user: TestUser,
        val pin: String,
    )

    /** Pode reembolsar sem teto: nenhuma aprovação. */
    fun manager(openShift: Boolean = true): Requester =
        Requester(
            iam.createUserWith(
                TestGrant(folioRead, ALL),
                TestGrant(operate, ALL),
                TestGrant(refund, ALL, mapOf(BillingPermissions.MAX_AMOUNT to LimitValue.Unlimited)),
            ),
        ).also { if (openShift) billing.openShift(it.auth) }

    /** Lê e opera o caixa, mas não reembolsa: sempre pede aprovação. */
    fun clerk(openShift: Boolean = true): Requester =
        Requester(iam.createUserWith(TestGrant(folioRead, ALL), TestGrant(operate, ALL))).also {
            if (openShift) billing.openShift(it.auth)
        }

    fun approver(): Approver {
        val user =
            iam.createUserWith(
                TestGrant(refund, ALL, mapOf(BillingPermissions.MAX_AMOUNT to LimitValue.Unlimited)),
            )
        val pin = (PIN_MIN..PIN_MAX).random().toString()
        iam.setPin(user, pin)
        return Approver(user, pin)
    }

    fun approve(
        requester: Requester,
        required: JsonNode,
        approver: Approver,
    ): MockHttpServletResponse =
        iam.call(
            POST,
            "/api/v1/auth/approvals",
            requester.auth,
            mapOf(
                "action" to required["action"].asString(),
                "permission" to required["permission"].asString(),
                "resourceRef" to required["resourceRef"].asString(),
                "limit" to
                    mapOf(
                        "key" to required["limit"]["key"].asString(),
                        "amount" to required["limit"]["amount"].asString(),
                    ),
                "approverLogin" to approver.user.login,
                "approverPin" to approver.pin,
                "reason" to "Conferido com o hóspede",
            ),
        )

    /** Uma conta com um Pix de [ReceiptRequestFixtures.AMOUNT] pago e registrado; devolve a conta e o recebimento. */
    fun paidPix(secret: String): Pair<UUID, UUID> {
        val folio = billing.openFolio()
        val payer = receipts.cashier()
        billing.openShift(payer.auth)
        val request = receipts.request(folio, payer)
        receipts.confirmByWebhook(request, secret) shouldBe "COMPLETED"
        return folio to receipts.paymentsOf(folio).single().id
    }

    /** O `FAKE_PSP` aceita qualquer `PUT /pix/{e2eid}/devolucao/{id}`, em processamento, com o valor pedido. */
    fun stubRefundAny() {
        FakePspTestServer.server.stubFor(
            put(urlPathMatching(REFUND_PATH))
                .withHeader("Authorization", equalTo(FakePspTestServer.bearer))
                .willReturn(
                    aResponse()
                        .withStatus(CREATED)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody(
                            FakePspTestServer.refund(
                                "{{request.pathSegments.[5]}}",
                                RETURN_ID,
                                "{{jsonPath request.body '\$.valor'}}",
                                "EM_PROCESSAMENTO",
                            ),
                        ),
                ),
        )
    }

    /** Quantos `PUT` de devolução o `FAKE_PSP` recebeu. */
    fun puts(): Int = FakePspTestServer.server.findAll(putRequestedFor(urlPathMatching(REFUND_PATH))).size

    @Suppress("LongParameterList") // o corpo e os cabeçalhos opcionais da chamada
    fun request(
        folio: UUID,
        payment: Any?,
        amount: Any?,
        auth: RequestPostProcessor,
        approvalToken: String? = null,
        idempotencyKey: String? = UuidV7.generate().toString(),
        reason: Any? = "Hóspede desistiu",
    ): MockHttpServletResponse =
        requestBody(
            folio,
            mapOf("paymentId" to payment, "amount" to amount, "reason" to reason),
            auth,
            approvalToken,
            idempotencyKey,
        )

    fun requestBody(
        folio: UUID,
        body: Map<String, Any?>,
        auth: RequestPostProcessor,
        approvalToken: String? = null,
        idempotencyKey: String? = UuidV7.generate().toString(),
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/refund-requests",
            auth,
            body.filterValues { it != null },
            idempotencyKey = idempotencyKey,
            approvalToken = approvalToken,
        )

    fun requestRows(folio: UUID): Long =
        count("SELECT count(*) FROM billing.refund_request WHERE folio_id = :id", folio)

    fun paymentRows(folio: UUID): Long = count("SELECT count(*) FROM billing.payment WHERE folio_id = :id", folio)

    fun refundRows(payment: UUID): Long =
        count(
            "SELECT count(*) FROM payments.refund r JOIN payments.payment_intent i ON i.id = r.intent_id " +
                "JOIN billing.payment p ON p.payment_intent_id = i.id WHERE p.id = :id",
            payment,
        )

    private fun count(
        sql: String,
        id: UUID,
    ): Long =
        jdbc
            .sql(sql)
            .param("id", id)
            .query(Long::class.java)
            .single()

    companion object {
        const val REFUND_PATH = "${FakePspTestServer.BASE_PATH}/pix/.+/devolucao/.+"
        const val RETURN_ID = "D12345678202611211100orderrefund"
        const val CREATED = 201
        private const val PIN_MIN = 1000
        private const val PIN_MAX = 9999
    }
}
