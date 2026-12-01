package com.zeny.hotel.billing

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_SECOND_TERMINAL
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedOrder
import com.zeny.hotel.payments.TerminalAuthorizationTestSupport.Companion.authorizedPayment
import com.zeny.hotel.payments.TerminalOperationTestSupport
import com.zeny.hotel.payments.application.TerminalAuthorizationChecks
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * O pedido de caução integrada no Smart POS (D2 da E04 do M7), contra o `FAKE_PSP`: a order de pré-autorização sai
 * só depois da transação do pedido (com o provedor fora do ar, `201` com o envio `PENDING`, sem `500`); a verificação
 * pela consulta aprova e a leitura fica `AUTHORIZED`, com o envio e `held`. O apelido do terminal, nunca o id dele no
 * adquirente, aparece na resposta.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList") // os beans do fluxo
class CardAuthorizationRequestSmartPosTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired payments: PaymentsApi,
    @Autowired private val checks: TerminalAuthorizationChecks,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) : FakePspIntegrationTest() {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val support = TerminalAuthorizationTestSupport(payments, jdbc)
    private val operator: RequestPostProcessor =
        asUser(
            iam
                .createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
                    TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                ).id.value,
        )

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    private fun body() = mapOf("amount" to AMOUNT, "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))

    private fun orderCreated(
        orderId: String,
        status: Int,
    ) {
        val body =
            """{"id":"$orderId","type":"point","status":"created","capture_mode":"manual",""" +
                """"external_reference":"{{jsonPath request.body '$.external_reference'}}",""" +
                """"total_amount":"{{jsonPath request.body '$.transactions.payments[0].amount'}}",""" +
                """"config":{"point":{"terminal_id":"{{jsonPath request.body '$.config.point.terminal_id'}}"}},""" +
                """"transactions":{"payments":[]}}"""
        FakePspTestServer.server.stubFor(
            post(urlEqualTo(TerminalOperationTestSupport.ORDERS)).willReturn(
                aResponse()
                    .withStatus(status)
                    .withHeader("Content-Type", "application/json")
                    .withTransformers("response-template")
                    .withBody(body),
            ),
        )
    }

    private fun authorizationOf(id: UUID): CardAuthorizationId =
        CardAuthorizationId(
            jdbc
                .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
                .param("id", id)
                .query(UUID::class.java)
                .single(),
        )

    @Test
    fun `a Smart POS request sends the order after the transaction and the verification authorizes it`(): Unit =
        with(billing) {
            val folio = openFolio()
            orderCreated(ORDER_ID, CREATED)

            val response =
                call(POST, "/api/v1/folios/$folio/card-authorization-requests", operator, body())

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val created = response.expect(CREATED)
            val id = created.uuid("id")
            created["status"].asString() shouldBe "PENDING"
            created["mode"].asString() shouldBe "SMART_POS"
            created["terminal"].asString() shouldBe "POS-1"
            created["requestStatus"].asString() shouldBe "SENT"
            created["held"].asBoolean() shouldBe false
            created["releaseStatus"].isNull shouldBe true
            response.getContentAsString(Charsets.UTF_8) shouldNotContain ORDER_ID
            response.getContentAsString(Charsets.UTF_8) shouldNotContain
                TerminalOperationTestSupport.TERMINAL

            val authorization = authorizationOf(id)
            support.stubOrder(
                ORDER_ID,
                authorizedOrder(
                    support.reference(authorization),
                    ORDER_ID,
                    amount = AMOUNT,
                    payment = authorizedPayment(amount = AMOUNT),
                ),
            )
            checks.check(authorization) shouldBe TerminalCheckOutcome.Confirmed

            val read = call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator).expect(200)
            read["status"].asString() shouldBe "AUTHORIZED"
            read["requestStatus"].asString() shouldBe "SENT"
            read["held"].asBoolean() shouldBe false
            read["validUntil"].isNull shouldBe false
            read["terminal"].asString() shouldBe "POS-1"
        }

    @Test
    fun `with the provider down the request is 201 with the sending PENDING and never 500`(): Unit =
        with(billing) {
            val folio = openFolio()
            orderCreated(ORDER_ID, UNAVAILABLE)

            val response =
                call(POST, "/api/v1/folios/$folio/card-authorization-requests", operator, body())

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
            val created = response.expect(CREATED)
            created["status"].asString() shouldBe "PENDING"
            created["requestStatus"].asString() shouldBe "PENDING"
            val id = created.uuid("id")
            call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator)
                .expect(200)["requestStatus"]
                .asString() shouldBe "PENDING"
        }

    @Test
    fun `an unknown terminal alias is CARD_TERMINAL_UNKNOWN on card terminal and nothing is stored`(): Unit =
        with(billing) {
            val folio = openFolio()
            val unknown = mapOf("amount" to AMOUNT, "card" to mapOf("mode" to "SMART_POS", "terminal" to "POS-9"))

            val problem =
                call(POST, "/api/v1/folios/$folio/card-authorization-requests", operator, unknown)
                    .problem(400, "CARD_TERMINAL_UNKNOWN")

            problem["errors"][0]["field"].asString() shouldBe "card.terminal"
            jdbc
                .sql("SELECT count(*) FROM billing.card_authorization_request WHERE folio_id = :id")
                .param("id", folio)
                .query(Long::class.java)
                .single() shouldBe 0L
        }

    private companion object {
        const val AMOUNT = "500.00"
        const val ORDER_ID = "ORD01J9ABCDEFG0123456789"
        const val CREATED = 201
        const val UNAVAILABLE = 503
    }
}
