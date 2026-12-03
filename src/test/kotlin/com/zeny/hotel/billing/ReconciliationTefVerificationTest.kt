package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.application.ParsedStatement
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.UUID

/**
 * A venda TEF conferida (D8 da E05 do M7), com o reporte TEF real da E03: a venda casada com a transação do extrato do
 * adquirente passa a `reconciledAt` no `PaymentsApi`, a `RECONCILED` na leitura do pagamento e do pedido do
 * `billing`, e
 * a `card_transaction` não muda; a venda sem par segue `UNVERIFIED`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class ReconciliationTefVerificationTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val payments: PaymentsApi,
    @Autowired clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired store: ReconciliationStore,
    @Autowired properties: PaymentsProperties,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing
    private val zone = ZoneId.of("America/Sao_Paulo")

    /** O serviço com um relógio e uma data operacional três dias à frente: o dia do reporte já está fechado. */
    private val service: ReconciliationService =
        ReconciliationService(
            store,
            mockk<HotelApi> {
                every { timezone() } returns zone
                every { currentBusinessDate() } returns
                    clock
                        .instant()
                        .atZone(zone)
                        .toLocalDate()
                        .plusDays(3)
            },
            Clock.fixed(clock.instant().plus(Duration.ofDays(3)), ZoneId.of("UTC")),
            mockk<AuditContext>(relaxed = true),
            properties,
        )

    private fun approved(nsu: String): Map<String, Any?> =
        mapOf(
            "terminalId" to "T-01",
            "acquirer" to "STONE",
            "nsu" to nsu,
            "authorizationCode" to "A1B2C3",
            "brand" to "VISA",
            "last4" to "4242",
            "amount" to ReceiptRequestFixtures.AMOUNT,
            "approved" to true,
        )

    private fun newNsu(): String = (1..14).map { ('A'..'Z').random() }.joinToString("")

    private class Sale(
        val folio: UUID,
        val request: UUID,
        val payment: UUID,
        val intent: PaymentIntentId,
        val cashier: ReceiptRequestFixtures.Operator,
    )

    /** Uma venda TEF reportada (e o pagamento registrado), pelo fluxo real do pedido de recebimento. */
    private fun reportedSale(nsu: String): Sale =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val body =
                mapOf(
                    "method" to "CREDIT_CARD",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "card" to mapOf("mode" to "TEF"),
                )
            val request =
                call(POST, "/api/v1/folios/$folio/receipt-requests", cashier.auth, body).expect(201).uuid("id")
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests/$request/card-result",
                cashier.auth,
                approved(nsu),
                UuidV7.generate().toString(),
            ).expect(200)["outcome"].asString() shouldBe "RECORDED"
            val intent = receipts.intentOf(request)
            receipts.awaitListener(intent) shouldBe "COMPLETED"
            Sale(folio, request, receipts.paymentsOf(folio).single().id, PaymentIntentId(intent), cashier)
        }

    private fun verification(sale: Sale): Pair<String, String> =
        with(billing) {
            val payment =
                call(GET, "/api/v1/folios/${sale.folio}/payments/${sale.payment}", sale.cashier.auth).expect(200)
            val receipt =
                call(GET, "/api/v1/folios/${sale.folio}/receipt-requests/${sale.request}", sale.cashier.auth)
                    .expect(200)
            payment["card"]["verification"].asString() to receipt["card"]["verification"].asString()
        }

    private fun reconcileDayOf(
        sale: Sale,
        statement: List<ProviderTransaction>,
    ) {
        val reportedAt = payments.cardTransactions(sale.intent).single().reportedAt
        val day = reportedAt.atZone(zone).toLocalDate()
        service.reconcile(
            UuidV7.generate(),
            ReconciliationRequest(PaymentProviderCode.TEF, "STONE", day, day, statementFormat = "default"),
            ParsedStatement(statement, 0),
            ReconciliationSource.STATEMENT,
            null,
        )
    }

    private fun cardRow(sale: Sale): String =
        jdbc
            .sql("SELECT row(card_transaction.*)::text FROM payments.card_transaction WHERE intent_id = :intent")
            .param("intent", sale.intent.value)
            .query(String::class.java)
            .single()

    @Test
    fun `a TEF sale matched by the statement is RECONCILED in the contract and in the billing reads`() {
        val nsu = newNsu()
        val sale = reportedSale(nsu)
        val before = payments.cardTransactions(sale.intent).single()
        before.reconciledAt.shouldBeNull()
        verification(sale) shouldBe ("UNVERIFIED" to "UNVERIFIED")
        val rowBefore = cardRow(sale)

        reconcileDayOf(
            sale,
            listOf(
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    nsu,
                    Money.of(ReceiptRequestFixtures.AMOUNT),
                    before.reportedAt.plusSeconds(30),
                ),
            ),
        )

        payments
            .cardTransactions(sale.intent)
            .single()
            .reconciledAt
            .shouldNotBeNull()
        verification(sale) shouldBe ("RECONCILED" to "RECONCILED")
        // A venda não muda: a conferência é derivada de um item, nunca um UPDATE (RN-03).
        cardRow(sale) shouldBe rowBefore
    }

    @Test
    fun `a TEF sale with no pair in the statement stays UNVERIFIED`() {
        val sale = reportedSale(newNsu())

        reconcileDayOf(sale, emptyList())

        payments
            .cardTransactions(sale.intent)
            .single()
            .reconciledAt
            .shouldBeNull()
        verification(sale) shouldBe ("UNVERIFIED" to "UNVERIFIED")
    }
}
