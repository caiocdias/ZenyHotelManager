package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.billing.application.RefundRequestListeners
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.FakePspServed
import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.SynchronousPixChecks
import com.zeny.hotel.payments.application.PaymentRefunds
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
 * O reembolso "a alocar" como pendência do fechamento (D7 da E17 do M7): o pedido `UNALLOCATED` aparece em
 * `GET /api/v1/reports/end-of-day-pending` (`refundRequests`, só id, número da conta, forma e valor) e em
 * `ReportingApi.endOfDayPendingItems()` como `REFUND_UNALLOCATED`, sem valor nem nome no `detail`; depois de alocado,
 * some dos dois; o pedido que espera a devolução, o já registrado e o recusado nunca aparecem. O banco é compartilhado
 * e outros testes deixam pedidos "a alocar": tudo é achado pelo id do próprio pedido, nunca por contagem.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans do fluxo de ponta a ponta
class UnallocatedRefundRequestPendingTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val reporting: ReportingApi,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired receiptListener: PaymentSucceededListener,
    @Autowired provider: PaymentRefunds,
    @Autowired listeners: RefundRequestListeners,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, receiptListener)
    private val results = RefundResultFixtures(RefundRequestFixtures(iam, jdbc, receipts), jdbc, provider, listeners)
    private val refunds get() = results.refunds
    private val billing get() = results.billing
    private lateinit var secret: String

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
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
    @Suppress("LongMethod") // as quatro situações, a pendência nas duas leituras e a alocação
    fun `only the unallocated refund is a pending of the closing, and it leaves when allocated`() {
        val (folio, payment) = refunds.paidPix(secret)
        val number = billing.folio(folio)["number"].asString()
        val requester = refunds.manager()
        val awaiting = results.ask(folio, payment, "10.00", requester)
        val recorded = results.ask(folio, payment, "20.00", requester)
        val failed = results.ask(folio, payment, "30.00", requester)
        val unallocated = results.ask(folio, payment, "40.00", requester)
        results.confirmByProvider(recorded) shouldBe "COMPLETED"
        results.refuseByProvider(failed) shouldBe "COMPLETED"
        results.closeShift(results.row(unallocated).shiftId, requester.auth).status shouldBe OK
        results.confirmByProvider(unallocated) shouldBe "COMPLETED"
        results.row(awaiting).status shouldBe "AWAITING_REFUND"
        results.row(recorded).status shouldBe "RECORDED"
        results.row(failed).status shouldBe "FAILED"
        results.row(unallocated).status shouldBe "UNALLOCATED"

        val mine = pending()["refundRequests"].values().filter { it["refundRequestId"].asString() in idsOf(folio) }
        mine.map { it["refundRequestId"].asString() } shouldBe listOf(unallocated.toString())
        val row = mine.single()
        row["folioId"].asString() shouldBe folio.toString()
        row["folioNumber"].asString() shouldBe number
        row["method"].asString() shouldBe "PIX"
        row["amount"].asString() shouldBe "40.00"
        row["settledAt"].isNull shouldBe false
        row.propertyNames().toSet() shouldBe
            setOf("refundRequestId", "folioId", "folioNumber", "method", "amount", "settledAt")

        val requests = setOf(awaiting, recorded, failed, unallocated)
        val items = reporting.endOfDayPendingItems().filter { it.reference in requests }
        items.map { Triple(it.kind.name, it.reference, it.detail) } shouldBe
            listOf(Triple("REFUND_UNALLOCATED", unallocated, "reembolso PIX a alocar da conta $number"))
        items.single().detail shouldNotContain "40.00"

        val allocator = refunds.manager()
        results.allocate(folio, unallocated, allocator.auth).status shouldBe OK

        pending()["refundRequests"].values().none { it["refundRequestId"].asString() == "$unallocated" } shouldBe true
        reporting.endOfDayPendingItems().none { it.reference == unallocated } shouldBe true
    }

    private fun idsOf(folio: UUID): Set<String> =
        jdbc
            .sql("SELECT id FROM billing.refund_request WHERE folio_id = :folio")
            .param("folio", folio)
            .query(UUID::class.java)
            .list()
            .map { it.toString() }
            .toSet()

    private fun pending(): JsonNode = with(iam) { call(GET, "/api/v1/reports/end-of-day-pending", asAdmin()).ok() }

    private companion object {
        const val OK = RefundResultFixtures.OK
    }
}
