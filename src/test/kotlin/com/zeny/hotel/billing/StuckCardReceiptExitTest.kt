package com.zeny.hotel.billing

import com.zeny.hotel.billing.application.PaymentSucceededListener
import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.payments.ahead
import com.zeny.hotel.payments.infrastructure.TefExpiryJob
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID

/**
 * O pedido de recebimento de cartão parado com a intenção vencida (E32 do M7): a saída é o vencimento da intenção pelo
 * `payments` (o job do TEF; no Smart POS, a prova da consulta), com a trilha `payments.payment-intent.expire`. O pedido
 * segue `AWAITING_PAYMENT` (nenhuma linha muda, nenhum valor novo de enum), mostra `card.chargeStatus = EXPIRED` como o
 * motivo, deixa de segurar o acerto da conta e não impede um pedido novo.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@Suppress("LongParameterList") // os beans do apoio
class StuckCardReceiptExitTest(
    @Autowired iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired payments: PaymentsApi,
    @Autowired private val clock: MutableClock,
    @Autowired listener: PaymentSucceededListener,
    @Autowired private val expiry: TefExpiryJob,
    @Autowired private val billingApi: BillingApi,
    @Autowired private val transactions: TransactionTemplate,
) {
    private val receipts = ReceiptRequestFixtures(iam, mockMvc, jsonMapper, jdbc, payments, clock, listener)
    private val billing get() = receipts.billing

    private fun cardRequest(
        folio: UUID,
        operator: ReceiptRequestFixtures.Operator,
    ): UUID =
        with(billing) {
            call(
                POST,
                "/api/v1/folios/$folio/receipt-requests",
                operator.auth,
                mapOf(
                    "method" to "CREDIT_CARD",
                    "amount" to ReceiptRequestFixtures.AMOUNT,
                    "card" to mapOf("mode" to "TEF"),
                    "expiresInMinutes" to 1,
                ),
            ).expect(CREATED).uuid("id")
        }

    private fun settle(folio: UUID) =
        checkNotNull(transactions.execute { billingApi.settleFolioDeposits(FolioId(folio)) })

    private fun expiryTrail(intent: UUID): Int =
        jdbc
            .sql("SELECT count(*) FROM audit.audit_entry WHERE action = :action AND entity_id = :id")
            .param("action", "payments.payment-intent.expire")
            .param("id", intent.toString())
            .query(Int::class.java)
            .single()

    @Test
    fun `an expired TEF card request leaves by the expiry, shows EXPIRED and stops holding the settlement`(): Unit =
        with(billing) {
            val folio = openFolio()
            val cashier = receipts.cashier()
            openShift(cashier.auth)
            val request = cardRequest(folio, cashier)
            shouldThrow<DepositSettlementInProgressException> { settle(folio) }

            clock.ahead(Duration.ofMinutes(2)) { expiry.run() }

            val read = call(GET, "/api/v1/folios/$folio/receipt-requests/$request", cashier.auth).expect(OK)
            read["status"].asString() shouldBe "AWAITING_PAYMENT"
            read["card"]["chargeStatus"].asString() shouldBe "EXPIRED"
            expiryTrail(receipts.intentOf(request)) shouldBe 1
            settle(folio)
            receipts.paymentsOf(folio) shouldBe emptyList()
            cardRequest(folio, cashier)
        }

    private companion object {
        const val CREATED = 201
        const val OK = 200
    }
}
