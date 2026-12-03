package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.StatementCsvParser
import com.zeny.hotel.payments.application.StatementInvalidException
import com.zeny.hotel.payments.application.StatementProblemReason
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import java.time.ZoneId
import java.util.UUID

/**
 * A rodada de correção da revisão final da E05: o NSU do TEF com mais de 12 dígitos é recusado com `REFERENCE`, o
 * provedor desconhecido do extrato é `400`, o motivo é aparado e gravado aparado, o formato com `,` no delimitador e
 * no decimal é recusado no boot e a intenção Pix `SUCCEEDED` sem endToEndId entra como `PAYMENT_WITHOUT_TRANSACTION`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class ReconciliationReviewFixesTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)
    private val zone = ZoneId.of("America/Sao_Paulo")

    @Test
    fun `a TEF statement NSU with more than 12 digits is REFERENCE, a card id of a provider keeps 13`() {
        val csv = "kind,reference,amount,occurredAt\nCARD,AB1234567890123,10.00,2026-12-01T10:00:00Z\n".toByteArray()
        val format = PaymentsProperties.StatementFormat()

        val failure =
            shouldThrow<StatementInvalidException> { StatementCsvParser().parse(format, csv, zone, tef = true) }

        failure.problems.map { it.reason } shouldContainExactly listOf(StatementProblemReason.REFERENCE)
        StatementCsvParser().parse(format, csv, zone).transactions.size shouldBe 1
    }

    @Test
    fun `a format with comma as delimiter and as decimal separator is refused at boot`() {
        shouldThrow<IllegalArgumentException> {
            PaymentsProperties.StatementFormat(delimiter = ",", decimalSeparator = ",")
        }
        PaymentsProperties.StatementFormat(delimiter = ";", decimalSeparator = ",")
    }

    @Test
    fun `a statement of an unknown provider is 400`(): Unit =
        with(iam) {
            val day = support.day(395)
            val response =
                mockMvc
                    .request(POST, "$PATH/statements?format=default&provider=NOPE&from=$day&to=$day") {
                        with(asUser(manager()))
                        contentType = MediaType("text", "csv")
                        content = "kind,reference,amount,occurredAt\n".toByteArray()
                    }.andReturn()
                    .response

            response.problem(BAD_REQUEST, "VALIDATION_FAILED")
        }

    @Test
    fun `the reason is trimmed before the check and stored trimmed`(): Unit =
        with(iam) {
            val day = support.day(396)
            val e2e = support.newEndToEndId()
            val intent = support.pix(e2e, "40.00", support.at(day, 12, 0))
            val run =
                support.reconcile(
                    ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day),
                    listOf(support.pixTransaction(e2e, "41.00", support.at(day, 12, 0))),
                )
            val itemId = support.items(run).single { it.intentId == intent }.id
            val manager = asUser(manager())

            call(POST, "$PATH/items/$itemId/resolution", manager, mapOf("reason" to "  ab  "))
                .problem(BAD_REQUEST, "VALIDATION_FAILED")
            call(POST, "$PATH/items/$itemId/resolution", manager, mapOf("reason" to "   Conferido   "))
                .expectStatus(CREATED)!!["reason"]
                .asString() shouldBe "Conferido"
        }

    @Test
    fun `a succeeded Pix intent without endToEndId is a payment without transaction`() {
        val day = support.day(397)
        val id = UuidV7.generate()
        jdbc
            .sql(
                """
                INSERT INTO payments.payment_intent (id, purpose, target_type, target_id, amount, provider, status,
                    provider_reference, created_at, succeeded_at, version)
                VALUES (:id, 'test.payment', 'test.target', gen_random_uuid(), 12.00, 'FAKE_PSP', 'SUCCEEDED',
                    'abcdefghijklmnopqrstuvwxyzabcdef', :created, :at, 0)
                """.trimIndent(),
            ).param("id", id)
            .param("created", support.at(day, 11, 0).atOffset(java.time.ZoneOffset.UTC))
            .param("at", support.at(day, 11, 1).atOffset(java.time.ZoneOffset.UTC))
            .update()

        val run =
            support.reconcile(ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day), emptyList())

        val item = support.items(run).single()
        item.result shouldBe ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION
        item.intentId shouldBe id
        item.transactionKind shouldBe ProviderTransactionKind.PIX
        item.divergenceKey shouldBe "v1:PAYMENT_WITHOUT_TRANSACTION:$id"
    }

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
