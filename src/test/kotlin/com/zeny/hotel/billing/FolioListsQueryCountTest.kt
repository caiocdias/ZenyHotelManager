package com.zeny.hotel.billing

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
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.resetFakePspSettings
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import com.zeny.hotel.testsupport.QueryCount
import com.zeny.hotel.testsupport.QueryCountConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.RequestPostProcessor
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * As listas da conta não fazem uma consulta por linha (E33 do M7): a lista de pedidos de recebimento (Pix e cartão),
 * a de pagamentos (com o cartão da venda) e a de pedidos de reembolso leem o `payments` em lote, então o número de
 * comandos JDBC de uma leitura não cresce com o número de linhas ([QueryCount], contexto próprio). Cada medida vem
 * depois de uma leitura igual, para os caches da autorização já estarem quentes.
 */
@IntegrationTest
@Import(
    IamTestConfiguration::class,
    MutableClockConfiguration::class,
    IntegratedProvidersTestConfiguration::class,
    QueryCountConfiguration::class,
)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do apoio
class FolioListsQueryCountTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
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
    private val refunds = RefundRequestFixtures(iam, jdbc, receipts)
    private val billing get() = receipts.billing

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        receipts.stubCreateAnyCharge()
        refunds.stubRefundAny()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `the receipt request and payment lists read the same number of statements for 2 and for 6 rows`() {
        val folio = billing.openFolio()
        val cashier = receipts.cashier()
        billing.openShift(cashier.auth)
        val receiptsPath = "/api/v1/folios/$folio/receipt-requests"
        val paymentsPath = "/api/v1/folios/$folio/payments"

        pixAndCard(folio, cashier)
        val few = statements(receiptsPath, cashier.auth, rows = 2) to statements(paymentsPath, cashier.auth, rows = 1)
        repeat(2) { pixAndCard(folio, cashier) }
        val many = statements(receiptsPath, cashier.auth, rows = 6) to statements(paymentsPath, cashier.auth, rows = 3)

        withClue("pedidos de recebimento") { many.first shouldBe few.first }
        withClue("pagamentos") { many.second shouldBe few.second }
    }

    @Test
    fun `the refund request list reads the same number of statements for 1 and for 3 rows`() {
        val (folio, payment) = refunds.paidPix(iam.generateWebhookSecret(FakePspIntegrationTest.FAKE_PSP))
        val manager = refunds.manager()
        val path = "/api/v1/folios/$folio/refund-requests"

        refundOf(folio, payment, manager.auth)
        val few = statements(path, manager.auth, rows = 1)
        repeat(2) { refundOf(folio, payment, manager.auth) }
        val many = statements(path, manager.auth, rows = 3)

        many shouldBe few
    }

    /** Um pedido Pix pendente e um pedido de cartão TEF com a venda aprovada e o pagamento registrado. */
    private fun pixAndCard(
        folio: UUID,
        cashier: ReceiptRequestFixtures.Operator,
    ) {
        receipts.request(folio, cashier)
        val card =
            with(billing) {
                call(
                    POST,
                    "/api/v1/folios/$folio/receipt-requests",
                    cashier.auth,
                    mapOf(
                        "method" to "CREDIT_CARD",
                        "amount" to ReceiptRequestFixtures.AMOUNT,
                        "card" to mapOf("mode" to "TEF"),
                    ),
                ).expect(CREATED)["id"]
                    .asString()
                    .let(UUID::fromString)
            }
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$card/card-result",
                cashier.auth,
                mapOf(
                    "terminalId" to "T-01",
                    "acquirer" to "STONE",
                    "nsu" to (1..NSU_LENGTH).map { ('A'..'Z').random() }.joinToString(""),
                    "authorizationCode" to "A1B2C3",
                    "brand" to "VISA",
                    "last4" to "4242",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "approved" to true,
                ),
                UuidV7.generate().toString(),
            ).expect(OK)["outcome"].asString() shouldBe "RECORDED"
        }
        receipts.awaitListener(receipts.intentOf(card)) shouldBe "COMPLETED"
    }

    private fun refundOf(
        folio: UUID,
        payment: UUID,
        auth: RequestPostProcessor,
    ) {
        val response = refunds.request(folio, payment, "10.00", auth)
        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe CREATED }
    }

    /** Os comandos JDBC da leitura de [path] (depois de uma leitura igual, que aquece os caches), com [rows] linhas. */
    private fun statements(
        path: String,
        auth: RequestPostProcessor,
        rows: Int,
    ): Int =
        with(billing) {
            call(GET, path, auth).expect(OK)
            val (response, count) = QueryCount.count { call(GET, path, auth) }
            response.expect(OK)["items"].size() shouldBe rows
            count
        }

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val NSU_LENGTH = 8
    }
}
