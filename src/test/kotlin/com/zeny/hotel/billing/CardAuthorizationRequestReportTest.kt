package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.CARD_PROVIDER_FAKE_PSP
import com.zeny.hotel.payments.FAKE_PSP_SHORT_READ_TIMEOUT
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SMART_POS_TERMINALS
import com.zeny.hotel.payments.enableFakePsp
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * O reporte TEF da pré-autorização pela conta (D3 da E04 do M7): o `card-result` aprovado grava e a leitura passa a
 * `AUTHORIZED`, o repetido devolve o mesmo `outcome`, o recusado fica `DECLINED`; o número de cartão no NSU é
 * `400 CARD_NUMBER_NOT_ACCEPTED` sem eco e sem gravar nada; o pedido Smart POS não recebe reporte (`409
 * CARD_AUTHORIZATION_REQUEST_NOT_TEF`, sem chamar o `payments`); sem `billing.payments.receive`, `403`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@Suppress("LongParameterList", "TooManyFunctions") // os beans do apoio; um cenário por critério
class CardAuthorizationRequestReportTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
) : FakePspIntegrationTest() {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing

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

    private fun requested(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
        card: Map<String, Any?> = mapOf("mode" to "TEF"),
    ): UUID =
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/card-authorization-requests",
                operator.auth,
                mapOf("amount" to "500.00", "card" to card),
            ).expect(201).uuid("id")
        }

    private fun report(
        folio: UUID,
        id: UUID,
        auth: RequestPostProcessor,
        nsu: String? = NSU,
        approved: Boolean = true,
        key: String = UuidV7.generate().toString(),
        path: String = "card-result",
    ): MockHttpServletResponse =
        billing.call(
            POST,
            "/api/v1/folios/$folio/card-authorization-requests/$id/$path",
            auth,
            mapOf(
                "terminalId" to "T-01",
                "acquirer" to "STONE",
                "nsu" to nsu,
                "authorizationCode" to "PRE123",
                "brand" to "VISA",
                "last4" to "1234",
                "amount" to "500.00",
                "approved" to approved,
            ).filterValues { it != null },
            key,
        )

    private fun read(
        folio: UUID,
        id: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ) = with(billing) { call(GET, "/api/v1/folios/$folio/card-authorization-requests/$id", operator.auth).expect(200) }

    private fun newNsu(): String = (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString("")

    private fun reportRows(): Long =
        jdbc.sql("SELECT count(*) FROM payments.card_authorization_report").query(Long::class.java).single()

    @Test
    fun `an approved TEF report authorizes the request and a replay returns the same outcome`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)
            read(folio, id, cashier)["status"].asString() shouldBe "PENDING"

            val key = UuidV7.generate().toString()
            val nsu = newNsu()
            val before = reportRows()
            val first = report(folio, id, cashier.auth, nsu = nsu, key = key)

            withClue(first.getContentAsString(Charsets.UTF_8)) { first.status shouldBe 200 }
            first.expect(200)["outcome"].asString() shouldBe "RECORDED"
            val authorized = read(folio, id, cashier)
            authorized["status"].asString() shouldBe "AUTHORIZED"
            authorized["nsu"].asString() shouldBe nsu
            authorized["last4"].asString() shouldBe "1234"
            report(folio, id, cashier.auth, nsu = nsu, key = key).expect(200)["outcome"].asString() shouldBe "RECORDED"
            report(folio, id, cashier.auth, nsu = nsu).expect(200)["outcome"].asString() shouldBe "RECORDED"
            reportRows() shouldBe before + 1
        }

    @Test
    fun `a declined TEF report leaves the request DECLINED`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)

            report(folio, id, cashier.auth, nsu = null, approved = false)
                .expect(200)["outcome"]
                .asString() shouldBe "DECLINED"

            read(folio, id, cashier)["status"].asString() shouldBe "DECLINED"
        }

    @Test
    fun `a card number in the NSU is refused without echo and nothing is stored`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)
            val before = reportRows()

            val response = report(folio, id, cashier.auth, nsu = "4111111111111111")

            response.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            response.getContentAsString(Charsets.UTF_8) shouldNotContain "4111111111111111"
            reportRows() shouldBe before
            read(folio, id, cashier)["status"].asString() shouldBe "PENDING"
        }

    @Test
    fun `the reports of a Smart POS request are CARD_AUTHORIZATION_REQUEST_NOT_TEF and reach nothing`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier, mapOf("mode" to "SMART_POS", "terminal" to "POS-1"))
            val before = reportRows()

            report(folio, id, cashier.auth).problem(409, "CARD_AUTHORIZATION_REQUEST_NOT_TEF")
            report(folio, id, cashier.auth, path = "release-result")
                .problem(409, "CARD_AUTHORIZATION_REQUEST_NOT_TEF")

            reportRows() shouldBe before
            read(folio, id, cashier)["status"].asString() shouldBe "PENDING"
        }

    @Test
    fun `a report through another folio is 404 and without the receive permission is 403`(): Unit =
        with(billing) {
            val folio = openFolio()
            val other = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)
            val before = reportRows()
            val reader =
                asUser(
                    iam
                        .createUserWith(
                            TestGrant(BillingTestSupport.definition(BillingPermissions.FOLIOS_READ), ALL),
                        ).id.value,
                )

            report(other, id, cashier.auth).problem(404, "CARD_AUTHORIZATION_REQUEST_NOT_FOUND")
            report(folio, id, reader).problem(403, "PERMISSION_DENIED")
            report(folio, id, reader, path = "release-result").problem(403, "PERMISSION_DENIED")

            reportRows() shouldBe before
        }

    @Test
    fun `a capture body with an unknown field is 400 VALIDATION_FAILED on that field`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            val id = requested(folio, cashier)

            val problem =
                call(
                    POST,
                    "/api/v1/folios/$folio/card-authorization-requests/$id/capture",
                    cashier.auth,
                    mapOf("amount" to "100.00", "extra" to "x"),
                ).problem(400, "VALIDATION_FAILED")

            problem.toString().contains("extra") shouldBe true
        }

    private companion object {
        const val NSU = "AUTHNSU999"
        const val NSU_LENGTH = 14
    }
}
