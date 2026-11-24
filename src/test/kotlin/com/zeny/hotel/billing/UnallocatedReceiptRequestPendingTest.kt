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
import com.zeny.hotel.reporting.ReportingApi
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Executor

/**
 * O recebimento "a alocar" como pendência do fechamento (D7 da E15 do M7): o pedido `UNALLOCATED` aparece em
 * `GET /api/v1/reports/end-of-day-pending` (`receiptRequests`) e em `ReportingApi.endOfDayPendingItems()` como
 * `RECEIPT_UNALLOCATED`, sem valor nem nome no `detail`; depois de alocado, some dos dois; o pedido que ainda espera o
 * pagamento (`AWAITING_PAYMENT`) e o já registrado (`RECORDED`) nunca aparecem. O banco é compartilhado e os testes de
 * recebimento deixam pedidos "a alocar": tudo é achado pelo id do próprio pedido, nunca por contagem.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class UnallocatedReceiptRequestPendingTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val reporting: ReportingApi,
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
    private val billing = receipts.billing
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        receipts.stubCreateAnyCharge()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    @Suppress("LongMethod") // as três situações, a pendência nas duas leituras e a alocação
    fun `only the unallocated request is a pending of the closing, and it leaves when allocated`(): Unit =
        with(receipts) {
            val folio = billing.openFolio()
            val folioNumber = billing.folio(folio)["number"].asString()
            val cashier = cashier()
            val shift = billing.openShift(cashier.auth)
            val awaiting = request(folio, cashier)
            val recorded = request(folio, cashier)
            confirmByWebhook(recorded, secret) shouldBe "COMPLETED"
            receipt(recorded).status shouldBe "RECORDED"
            closeShift(shift, cashier).status shouldBe OK
            val second = billing.openShift(cashier.auth)
            val unallocated = request(folio, cashier)
            closeShift(second, cashier).status shouldBe OK
            confirmByWebhook(unallocated, secret) shouldBe "COMPLETED"
            receipt(unallocated).status shouldBe "UNALLOCATED"
            receipt(awaiting).status shouldBe "AWAITING_PAYMENT"

            val body = pending()
            val mine = body["receiptRequests"].values().filter { it["receiptRequestId"].asString() in ids(folio) }
            mine.map { it["receiptRequestId"].asString() } shouldBe listOf(unallocated.toString())
            val row = mine.single()
            row["folioId"].asString() shouldBe folio.toString()
            row["folioNumber"].asString() shouldBe folioNumber
            row["method"].asString() shouldBe "PIX"
            row["amount"].asString() shouldBe AMOUNT
            row["confirmedAt"].isNull shouldBe false
            row.propertyNames().toSet() shouldBe
                setOf("receiptRequestId", "folioId", "folioNumber", "method", "amount", "confirmedAt")

            val requests = setOf(awaiting, recorded, unallocated)
            val items = reporting.endOfDayPendingItems().filter { it.reference in requests }
            items.map { Triple(it.kind.name, it.reference, it.detail) } shouldBe
                listOf(Triple("RECEIPT_UNALLOCATED", unallocated, "recebimento PIX a alocar da conta $folioNumber"))
            items.single().detail shouldNotContain AMOUNT

            val allocator = cashier()
            billing.openShift(allocator.auth)
            allocate(folio, unallocated, allocator.auth).status shouldBe OK

            pending()["receiptRequests"].values().none { it["receiptRequestId"].asString() == "$unallocated" } shouldBe
                true
            reporting.endOfDayPendingItems().none { it.reference == unallocated } shouldBe true
        }

    private fun ids(folio: UUID): Set<String> =
        jdbc
            .sql("SELECT id FROM billing.receipt_request WHERE folio_id = :folio")
            .param("folio", folio)
            .query(UUID::class.java)
            .list()
            .map { it.toString() }
            .toSet()

    private fun pending(): JsonNode = with(iam) { call(GET, "/api/v1/reports/end-of-day-pending", asAdmin()).ok() }

    private companion object {
        const val OK = ReceiptRequestFixtures.OK
        const val AMOUNT = ReceiptRequestFixtures.AMOUNT
    }
}
