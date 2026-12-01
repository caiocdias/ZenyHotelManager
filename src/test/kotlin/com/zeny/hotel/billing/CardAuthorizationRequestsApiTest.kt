package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardPaymentsTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * O pedido de caução integrada na conta, no TEF (D1, D2 e D6 da E04 do M7): `201` com `PENDING`, o modo e o `Location`;
 * a pré-autorização aprovada pelo `payments` aparece `AUTHORIZED` na leitura com a validade e o cartão (bandeira e 4
 * últimos); a lista pagina por cursor; a conta encerrada, a permissão, o pedido de outra conta e o `terminal` errado
 * são recusados; a resposta nunca traz o id da pré-autorização do `payments`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por critério
class CardAuthorizationRequestsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val payments: PaymentsApi,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val terminal = CardPaymentsTestSupport(payments, jdbc)
    private val operator: RequestPostProcessor =
        asUser(
            iam
                .createUserWith(
                    TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
                    TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                ).id.value,
        )

    private fun body(
        amount: String = AMOUNT,
        card: Map<String, Any?> = mapOf("mode" to "TEF"),
    ): Map<String, Any?> = mapOf("amount" to amount, "card" to card)

    private fun request(
        folio: UUID,
        auth: RequestPostProcessor = operator,
        body: Map<String, Any?> = body(),
    ): MockHttpServletResponse = billing.call(POST, "/api/v1/folios/$folio/card-authorization-requests", auth, body)

    private fun requested(folio: UUID): UUID =
        with(billing) {
            val response = request(folio)
            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            response.expect(201).uuid("id")
        }

    private fun read(
        folio: UUID,
        id: UUID,
        auth: RequestPostProcessor = operator,
    ): MockHttpServletResponse = billing.call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", auth)

    private fun authorizationOf(id: UUID): UUID =
        jdbc
            .sql("SELECT card_authorization_id FROM billing.card_authorization_request WHERE id = :id")
            .param("id", id)
            .query(UUID::class.java)
            .single()

    @Test
    fun `a TEF request is created PENDING with the location and never shows the payments authorization id`(): Unit =
        with(billing) {
            val folio = openFolio()

            val response = request(folio)

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe 201 }
            val created = response.expect(201)
            val id = created.uuid("id")
            created["folioId"].asString() shouldBe folio.toString()
            created["amount"].asString() shouldBe AMOUNT
            created["status"].asString() shouldBe "PENDING"
            created["mode"].asString() shouldBe "TEF"
            created["terminal"].isNull shouldBe true
            created["validUntil"].isNull shouldBe true
            created["capturedAmount"].asString() shouldBe "0.00"
            created["releasedAmount"].asString() shouldBe "0.00"
            created["captureReceiptRequestId"].isNull shouldBe true
            created["requestStatus"].isNull shouldBe true
            created["requestedAt"].isNull shouldBe false
            response.getHeader("Location") shouldBe "/api/v1/folios/$folio/card-authorization-requests/$id"
            val text = response.getContentAsString(Charsets.UTF_8)
            text shouldNotContain authorizationOf(id).toString()
            read(folio, id).getContentAsString(Charsets.UTF_8) shouldNotContain authorizationOf(id).toString()
        }

    @Test
    fun `an approved report shows the request AUTHORIZED with the validity and the card`(): Unit =
        with(billing) {
            val folio = openFolio()
            val id = requested(folio)

            payments.reportCardAuthorizationResult(
                CardAuthorizationId(authorizationOf(id)),
                terminal.approved(amount = AMOUNT, terminal = "T-01"),
            )

            val read = read(folio, id).expect(200)
            read["status"].asString() shouldBe "AUTHORIZED"
            read["validUntil"].isNull shouldBe false
            read["terminal"].asString() shouldBe "T-01"
            read["brand"].asString() shouldBe "VISA"
            read["last4"].asString() shouldBe "1234"
            read["nsu"].isNull shouldBe false
            read["authorizationCode"].asString() shouldBe "AUTH01"
            read["acquirer"].asString() shouldBe "STONE"
        }

    @Test
    fun `the list paginates by cursor and an unreadable cursor is INVALID_CURSOR`(): Unit =
        with(billing) {
            val folio = openFolio()
            val first = requested(folio)
            val second = requested(folio)
            val path = "/api/v1/folios/$folio/card-authorization-requests"

            val page = call(GET, "$path?limit=1", operator).expect(200)

            page["items"].size() shouldBe 1
            page["items"][0].uuid("id") shouldBe first
            page["nextCursor"].isNull shouldBe false
            val next = call(GET, "$path?limit=1&cursor=${page["nextCursor"].asString()}", operator).expect(200)
            next["items"].size() shouldBe 1
            next["items"][0].uuid("id") shouldBe second
            next["nextCursor"].isNull shouldBe true
            call(GET, "$path?cursor=lixo", operator).problem(400, "INVALID_CURSOR")
            call(GET, "/api/v1/folios/${UUID.randomUUID()}/card-authorization-requests", operator)
                .problem(404, "FOLIO_NOT_FOUND")
        }

    @Test
    fun `a closed folio, a missing folio and a missing permission are refused`(): Unit =
        with(billing) {
            val closing = openFolio()
            call(POST, "/api/v1/folios/$closing/close", admin).expect(200)
            request(closing).problem(409, "FOLIO_CLOSED")
            request(UUID.randomUUID()).problem(404, "FOLIO_NOT_FOUND")

            val folio = openFolio()
            val id = requested(folio)
            val reader =
                asUser(
                    iam
                        .createUserWith(
                            TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                        ).id.value,
                )
            val receiver =
                asUser(
                    iam
                        .createUserWith(
                            TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
                        ).id.value,
                )
            request(folio, reader).problem(403, "PERMISSION_DENIED")
            read(folio, id, receiver).problem(403, "PERMISSION_DENIED")
            billing
                .call(
                    GET,
                    "/api/v1/folios/$folio/card-authorization-requests",
                    receiver,
                ).problem(403, "PERMISSION_DENIED")
            read(folio, id, reader).expect(200)
            requestRows(closing) shouldBe 0L
        }

    @Test
    fun `a request of another folio is 404 CARD_AUTHORIZATION_REQUEST_NOT_FOUND`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val id = requested(folio)

            read(other, id).problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")
            read(folio, UUID.randomUUID()).problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")
        }

    @Test
    fun `the terminal is refused in TEF and absent in Smart POS`(): Unit =
        with(billing) {
            val folio = openFolio()

            val inTef = request(folio, body = body(card = mapOf("mode" to "TEF", "terminal" to "POS-1")))
            inTef.problem(400, "VALIDATION_FAILED")["errors"][0]["field"].asString() shouldBe "card.terminal"
            val missing = request(folio, body = body(card = mapOf("mode" to "SMART_POS")))
            missing.problem(400, "VALIDATION_FAILED")["errors"][0]["field"].asString() shouldBe "card.terminal"
            requestRows(folio) shouldBe 0L
        }

    @Test
    fun `the strict body refuses unknown fields and wrong types`(): Unit =
        with(billing) {
            val folio = openFolio()

            request(folio, body = body() + ("other" to 1)).problem(400, "VALIDATION_FAILED")
            request(folio, body = body(amount = "0.00")).problem(400, "PAYMENT_INVALID")
            request(
                folio,
                body = mapOf("amount" to 10, "card" to mapOf("mode" to "TEF")),
            ).problem(400, "VALIDATION_FAILED")
            request(folio, body = mapOf("amount" to AMOUNT)).problem(400, "VALIDATION_FAILED")
            request(folio, body = body() + ("expiresInMinutes" to 61)).problem(400, "VALIDATION_FAILED")
            requestRows(folio) shouldBe 0L
        }

    private fun requestRows(folio: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM billing.card_authorization_request WHERE folio_id = :id")
            .param("id", folio)
            .query(Long::class.java)
            .single()

    private companion object {
        const val AMOUNT = "500.00"
    }
}
