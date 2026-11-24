package com.zeny.hotel.reporting

import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.BillingTestSupport
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import org.dhatim.fastexcel.reader.CellType
import org.dhatim.fastexcel.reader.ReadableWorkbook
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Ataque do testador de etapa à aba "Recebimentos a alocar" da exportação das pendências do fechamento (D7 da E15 do
 * M7; lacuna da revisão da Task 3): com uma linha real "a alocar" no banco, o CSV e o XLSX trazem o pedido com o valor
 * como decimal (vírgula no CSV, número no XLSX) e o instante da confirmação igual ao do JSON; o pedido que ainda
 * espera o pagamento não entra. O banco é compartilhado: a linha é achada pelo id do próprio pedido.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class UnallocatedReceiptExportTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jdbc: JdbcClient,
    @Autowired jsonMapper: JsonMapper,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)

    @Test
    fun `the unallocated receipt sheet of the pending export carries the real row as decimal and instant`() {
        val folio = billing.openFolio()
        val folioNumber = billing.folio(folio)["number"].asString()
        val operate = TestGrant(BillingTestSupport.definition(BillingPermissions.CASHIER_OPERATE), ALL)
        val shift = billing.openShift(asUser(iam.createUserWith(operate).id.value))
        val unallocated = insert(folio, shift, "UNALLOCATED", CONFIRMED)
        val awaiting = insert(folio, shift, "AWAITING_PAYMENT", null)

        val json =
            with(iam) { call(GET, "/api/v1/reports/end-of-day-pending", asAdmin()).ok() }["receiptRequests"]
                .values()
                .single { it["receiptRequestId"].asString() == "$unallocated" }
        val confirmedAt = json["confirmedAt"].asString()
        Instant.parse(confirmedAt) shouldBe Instant.parse(CONFIRMED)

        val csv = export("csv").getContentAsString(Charsets.UTF_8)
        val lines = csv.split("\r\n")
        lines shouldContain "Recebimentos a alocar"
        val section = lines.dropWhile { it != "Recebimentos a alocar" }
        section[1] shouldBe "Pedido;Conta;Número da conta;Forma;Valor;Confirmado em"
        val row = section.single { it.startsWith("$unallocated;") }.split(';')
        row shouldBe listOf("$unallocated", "$folio", folioNumber, "PIX", "123,45", confirmedAt)
        csv.contains("$awaiting") shouldBe false

        ReadableWorkbook(ByteArrayInputStream(export("xlsx").contentAsByteArray)).use { workbook ->
            val sheet = workbook.sheets.toList().single { it.name == "Recebimentos a alocar" }
            val rows = sheet.read()
            rows.first().map { it.text } shouldBe
                listOf("Pedido", "Conta", "Número da conta", "Forma", "Valor", "Confirmado em")
            val mine = rows.single { it.getCellText(0) == "$unallocated" }
            mine.getCellText(1) shouldBe "$folio"
            mine.getCellText(2) shouldBe folioNumber
            mine.getCellText(3) shouldBe "PIX"
            mine.getCell(4).type shouldBe CellType.NUMBER
            mine.getCell(4).asNumber().compareTo(BigDecimal("123.45")) shouldBe 0
            mine.getCellText(5) shouldBe confirmedAt
            rows.none { it.getCellText(0) == "$awaiting" } shouldBe true
        }
    }

    private fun export(format: String) =
        mockMvc
            .request(GET, "/api/v1/reports/end-of-day-pending/$format") { with(iam.asAdmin()) }
            .andReturn()
            .response
            .also { it.status shouldBe OK }

    private fun insert(
        folio: UUID,
        shift: UUID,
        status: String,
        confirmedAt: String?,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO billing.receipt_request (id, folio_id, method, payment_intent_id, amount, deposit, " +
                    "requested_shift_id, requested_by, requested_at, status, confirmed_at, payment_id, version) " +
                    "VALUES (:id, :folio, 'PIX', :intent, 123.45, false, :shift, :by, now(), :status, " +
                    "CAST(:confirmedAt AS timestamptz), NULL, 0)",
            ).param("id", id)
            .param("folio", folio)
            .param("intent", UUID.randomUUID())
            .param("shift", shift)
            .param("by", UuidV7.generate())
            .param("status", status)
            .param("confirmedAt", confirmedAt)
            .update()
        return id
    }

    private companion object {
        const val OK = 200
        const val CONFIRMED = "2026-11-24T10:00:00.123456Z"
    }
}
