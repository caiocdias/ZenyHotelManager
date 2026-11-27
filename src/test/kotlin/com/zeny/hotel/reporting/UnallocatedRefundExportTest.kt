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
 * A aba "Reembolsos a alocar" da exportação das pendências do fechamento (D7 da E17 do M7): com uma linha real
 * "a alocar" no banco, o CSV e o XLSX trazem o pedido com o valor como decimal (vírgula no CSV, número no XLSX) e o
 * instante da confirmação igual ao do JSON; o pedido que ainda espera a devolução não entra. O banco é compartilhado:
 * a linha é achada pelo id do próprio pedido.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class UnallocatedRefundExportTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jdbc: JdbcClient,
    @Autowired jsonMapper: JsonMapper,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)

    @Test
    fun `the unallocated refund sheet of the pending export carries the real row as decimal and instant`() {
        val folio = billing.openFolio()
        val folioNumber = billing.folio(folio)["number"].asString()
        val cashier =
            iam.createUserWith(
                TestGrant(BillingTestSupport.definition(BillingPermissions.CASHIER_OPERATE), ALL),
                TestGrant(BillingTestSupport.definition(BillingPermissions.PAYMENTS_RECEIVE), ALL),
            )
        val auth = asUser(cashier.id.value)
        val shift = billing.openShift(auth)
        val payment =
            with(billing) {
                UUID.fromString(
                    pay(folio, auth, mapOf("method" to "CASH", "amount" to "200.00")).expect(201)["id"].asString(),
                )
            }
        val unallocated = insert(folio, payment, shift, "UNALLOCATED", SETTLED)
        val awaiting = insert(folio, payment, shift, "AWAITING_REFUND", null)

        val json =
            with(iam) { call(GET, "/api/v1/reports/end-of-day-pending", asAdmin()).ok() }["refundRequests"]
                .values()
                .single { it["refundRequestId"].asString() == "$unallocated" }
        val settledAt = json["settledAt"].asString()
        Instant.parse(settledAt) shouldBe Instant.parse(SETTLED)

        val csv = export("csv").getContentAsString(Charsets.UTF_8)
        val lines = csv.split("\r\n")
        lines shouldContain "Reembolsos a alocar"
        val section = lines.dropWhile { it != "Reembolsos a alocar" }
        section[1] shouldBe "Pedido;Conta;Número da conta;Forma;Valor;Confirmado em"
        val row = section.single { it.startsWith("$unallocated;") }.split(';')
        row shouldBe listOf("$unallocated", "$folio", folioNumber, "PIX", "123,45", settledAt)
        csv.contains("$awaiting") shouldBe false

        ReadableWorkbook(ByteArrayInputStream(export("xlsx").contentAsByteArray)).use { workbook ->
            val sheet = workbook.sheets.toList().single { it.name == "Reembolsos a alocar" }
            val rows = sheet.read()
            rows.first().map { it.text } shouldBe
                listOf("Pedido", "Conta", "Número da conta", "Forma", "Valor", "Confirmado em")
            val mine = rows.single { it.getCellText(0) == "$unallocated" }
            mine.getCellText(1) shouldBe "$folio"
            mine.getCellText(2) shouldBe folioNumber
            mine.getCellText(3) shouldBe "PIX"
            mine.getCell(4).type shouldBe CellType.NUMBER
            mine.getCell(4).asNumber().compareTo(BigDecimal("123.45")) shouldBe 0
            mine.getCellText(5) shouldBe settledAt
            rows.none { it.getCellText(0) == "$awaiting" } shouldBe true
        }
    }

    private fun export(format: String) =
        mockMvc
            .request(GET, "/api/v1/reports/end-of-day-pending/$format") { with(iam.asAdmin()) }
            .andReturn()
            .response
            .also { it.status shouldBe OK }

    @Suppress("LongParameterList") // as colunas variáveis de uma linha de teste
    private fun insert(
        folio: UUID,
        payment: UUID,
        shift: UUID,
        status: String,
        settledAt: String?,
    ): UUID {
        val id = UuidV7.generate()
        jdbc
            .sql(
                "INSERT INTO billing.refund_request (id, folio_id, payment_id, method, deposit, amount, reason, " +
                    "refund_id, requested_shift_id, requested_by, requested_at, status, settled_at, version) " +
                    "VALUES (:id, :folio, :payment, 'PIX', false, 123.45, 'Hóspede desistiu', :refund, :shift, :by, " +
                    "now(), :status, CAST(:settledAt AS timestamptz), 0)",
            ).param("id", id)
            .param("folio", folio)
            .param("payment", payment)
            .param("refund", UUID.randomUUID())
            .param("shift", shift)
            .param("by", UuidV7.generate())
            .param("status", status)
            .param("settledAt", settledAt)
            .update()
        return id
    }

    private companion object {
        const val OK = 200
        const val SETTLED = "2026-11-26T10:00:00.123456Z"
    }
}
