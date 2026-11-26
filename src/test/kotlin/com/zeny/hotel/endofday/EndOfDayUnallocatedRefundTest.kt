package com.zeny.hotel.endofday

import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.billing.BillingTestSupport.Companion.definition
import com.zeny.hotel.endofday.domain.EndOfDayRunId
import com.zeny.hotel.files.FilesTestConfiguration
import com.zeny.hotel.files.FilesTestSupport
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.reporting.ReportingPermissions
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.EndOfDayIntegrationTest
import com.zeny.hotel.testsupport.pdfText
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * O reembolso Pix "a alocar" no fechamento do dia com as etapas reais (D7 da E17 do M7): o pedido `UNALLOCATED`
 * vira uma `EndOfDayIssue` da etapa `end-of-day-pending` (tipo `REFUND_UNALLOCATED`, referência o id do pedido,
 * mensagem sem valor) e o PDF do dia o lista; o pedido que ainda espera a devolução não vira pendência. O banco é o
 * isolado do fechamento: afirma só pelo id do próprio pedido.
 */
@EndOfDayIntegrationTest
@Import(EndOfDayRealStepsTestConfiguration::class, FilesTestConfiguration::class)
@Suppress("LongParameterList") // os apoios do contexto
class EndOfDayUnallocatedRefundTest(
    @Autowired private val hotel: HotelApi,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val context: ApplicationContext,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val files: FilesTestSupport,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)

    @Test
    @Suppress("LongMethod") // o cenário, a pendência registrada e o PDF
    fun `the closing raises an issue for the unallocated refund and the day pdf lists it`() {
        val reader =
            iam.createUserWith(
                TestGrant(EndOfDayPermissions.permissions.single { it.code == EndOfDayPermissions.RUNS_READ }, ALL),
                TestGrant(
                    ReportingPermissions.permissions.single { it.code == ReportingPermissions.ARCHIVE_READ },
                    ALL,
                ),
            )
        val operator =
            iam.createUserWith(
                TestGrant(definition(BillingPermissions.CASHIER_OPERATE), ALL),
                TestGrant(definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
            )
        val folio = billing.openFolio()
        val number = billing.folio(folio)["number"].asString()
        val shift = billing.openShift(iam.asTestUser(operator))
        val payment =
            with(billing) {
                UUID.fromString(
                    pay(folio, iam.asTestUser(operator), mapOf("method" to "CASH", "amount" to "200.00"))
                        .expect(201)["id"]
                        .asString(),
                )
            }
        val unallocated = insertRequest(folio, payment, shift, operator.id.value, "UNALLOCATED", "75.00")
        val awaiting = insertRequest(folio, payment, shift, operator.id.value, "AWAITING_REFUND", "33.33")
        with(billing) {
            call(
                POST,
                "/api/v1/cashier-shifts/$shift/close",
                iam.asTestUser(operator),
                mapOf("counts" to emptyList<Any>()),
            ).expect(200)
        }
        val date = hotel.currentBusinessDate()
        try {
            val run = EndOfDayTestRuns.closeCurrentDate(context)

            val mine =
                issuesOf(run, iam.asTestUser(reader)).filter {
                    it["reference"].asString() in setOf("$unallocated", "$awaiting")
                }
            mine
                .map { Triple(it["stepName"].asString(), it["kind"].asString(), it["reference"].asString()) }
                .shouldContainExactly(Triple("end-of-day-pending", "REFUND_UNALLOCATED", "$unallocated"))
            mine.single()["message"].asString() shouldBe
                "REFUND_UNALLOCATED: reembolso PIX a alocar da conta $number"

            val archived =
                jdbc
                    .sql("SELECT file_id FROM reporting.archived_report WHERE business_date = :date")
                    .param("date", date)
                    .query(UUID::class.java)
                    .single()
            val (url, _) = files.downloadUrlOk(archived, iam.asTestUser(reader))
            val text = pdfText(files.serverGet(url).contentAsByteArray)
            text shouldContain "Reembolsos a alocar"
            text shouldContain "Conta $number"
            text shouldContain "PIX"
            text shouldContain "R$ 75,00"
            // O pedido que ainda espera a devolução (valor distinto) não aparece no PDF, nem o motivo livre.
            text shouldNotContain "33,33"
            text shouldNotContain "Hóspede desistiu"
        } finally {
            EndOfDayTestRuns.settle(context)
        }
    }

    private fun insertRequest(
        folio: UUID,
        payment: UUID,
        shift: UUID,
        by: UUID,
        status: String,
        amount: String,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO billing.refund_request (id, folio_id, payment_id, method, deposit, amount, reason, " +
                    "refund_id, requested_shift_id, requested_by, requested_at, status, settled_at, version) " +
                    "VALUES (:id, :folio, :payment, 'PIX', false, :amount, 'Hóspede desistiu', :refund, :shift, :by, " +
                    "now(), :status, CASE WHEN :status = 'AWAITING_REFUND' THEN NULL ELSE now() END, 0)",
            ).param("id", id)
            .param("folio", folio)
            .param("payment", payment)
            .param("refund", UUID.randomUUID())
            .param("shift", shift)
            .param("by", by)
            .param("status", status)
            .param("amount", amount.toBigDecimal())
            .update()
        return id
    }

    private fun issuesOf(
        run: EndOfDayRunId,
        auth: org.springframework.test.web.servlet.request.RequestPostProcessor,
    ): List<JsonNode> {
        val items = mutableListOf<JsonNode>()
        var cursor: String? = null
        do {
            val suffix = cursor?.let { "&cursor=$it" }.orEmpty()
            val page = iam.json(iam.call(GET, "/api/v1/end-of-day/runs/${run.value}/issues?limit=$PAGE$suffix", auth))
            items += page["items"].values()
            cursor = page["nextCursor"].takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        return items
    }

    private companion object {
        const val PAGE = 100
    }
}
