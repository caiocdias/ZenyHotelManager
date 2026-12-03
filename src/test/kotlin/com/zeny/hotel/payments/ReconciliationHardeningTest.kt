package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import org.springframework.test.web.servlet.request.RequestPostProcessor
import java.util.UUID

/**
 * Ataque do testador à E05 do M7: entradas que passam pela validação da API mas que o banco recusa pelos `CHECK`
 * da migração (referência de cartão com 13 dígitos ou mais, adquirente com cara de número de cartão, motivo com
 * espaços em volta) têm de virar `400` com código estável e nada gravado, nunca `500`, e nunca ecoar o número.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class ReconciliationHardeningTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)

    @Test
    fun `a statement card reference with 13 digits that is not a card number is 201 or 400, never 500`(): Unit =
        with(iam) {
            val day = support.day(391)
            val manager = asUser(manager())
            // 13 dígitos que não passam no Luhn: não é PAN para a guarda, mas o CHECK do item exige menos de 13.
            val csv = "kind,reference,amount,occurredAt\nCARD,1234567890123,10.00,${support.at(day, 10, 0)}\n"
            val before = runCount()

            val path = "$PATH/statements?format=default&provider=FAKE_PSP&from=$day&to=$day"
            val response = statement(path, manager, csv)

            // D1/D7 admitem o id do Smart POS até 40 caracteres (201, uma TRANSACTION_WITHOUT_PAYMENT); recusar o
            // extrato (400 RECONCILIATION_STATEMENT_INVALID, nada gravado) também cumpre. 500 não.
            withClue(response.getContentAsString(Charsets.UTF_8)) {
                response.status shouldBeIn listOf(CREATED, BAD_REQUEST)
            }
            if (response.status == BAD_REQUEST) {
                response.problem(BAD_REQUEST, "RECONCILIATION_STATEMENT_INVALID")
                runCount() shouldBe before
            }
        }

    @Test
    fun `an acquirer with a card number or 13 digits is 400, never echoed, nothing stored`(): Unit =
        with(iam) {
            val day = support.day(392)
            val manager = asUser(manager())
            val before = runCount()

            assertSoftly {
                listOf("4111111111111111", "1234567890123").forEach { acquirer ->
                    withClue(acquirer) {
                        val response =
                            statement(
                                "$PATH/statements?format=default&provider=TEF&acquirer=$acquirer&from=$day&to=$day",
                                manager,
                                "kind,reference,amount,occurredAt\n",
                            )
                        response.problem(BAD_REQUEST, "VALIDATION_FAILED")
                        response.getContentAsString(Charsets.UTF_8) shouldNotContain acquirer
                    }
                }
            }
            runCount() shouldBe before
        }

    @Test
    fun `a reason padded with spaces whose trimmed text is under 3 characters is 400, never 500`(): Unit =
        with(iam) {
            val day = support.day(393)
            val e2e = support.newEndToEndId()
            val intent = support.pix(e2e, "40.00", support.at(day, 12, 0))
            val run =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                    listOf(support.pixTransaction(e2e, "41.00", support.at(day, 12, 0))),
                )
            val itemId = support.items(run).single { it.intentId == intent }.id
            val manager = asUser(manager())

            val response = call(POST, "$PATH/items/$itemId/resolution", manager, mapOf("reason" to "   ab   "))

            withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe BAD_REQUEST }
            jdbc
                .sql("SELECT count(*) FROM payments.reconciliation_resolution WHERE item_id = :item")
                .param("item", itemId)
                .query(Long::class.java)
                .single() shouldBe 0L
        }

    private fun statement(
        path: String,
        auth: RequestPostProcessor,
        csv: String,
    ): MockHttpServletResponse =
        mockMvc
            .request(POST, path) {
                with(auth)
                contentType = MediaType("text", "csv")
                content = csv.toByteArray()
            }.andReturn()
            .response

    private fun runCount(): Long =
        jdbc.sql("SELECT count(*) FROM payments.reconciliation_run").query(Long::class.java).single()

    private fun IamTestSupport.manager(): UUID =
        createUserWith(
            TestGrant(
                PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.RECONCILIATION_MANAGE },
                PermissionScope.ALL,
            ),
        ).id.value

    private companion object {
        const val PATH = "/api/v1/payments/reconciliations"
        const val CREATED = 201
        const val BAD_REQUEST = 400
    }
}
