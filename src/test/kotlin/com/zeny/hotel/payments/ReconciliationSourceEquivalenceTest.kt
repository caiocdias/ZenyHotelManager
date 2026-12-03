package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.ReconciliationItemView
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationRunView
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationSource
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.payments.application.StatementCsvParser
import com.zeny.hotel.payments.infrastructure.FakePspTransactionHarness
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.LocalDate

/**
 * O mesmo conjunto de transações, lido pela porta (WireMock) e lido do extrato CSV, dá o mesmo resultado gravado
 * (D1 a D3 da E05 do M7): as mesmas contagens e os mesmos itens, sem os ids.
 */
@IntegrationTest
class ReconciliationSourceEquivalenceTest(
    @Autowired jdbc: JdbcClient,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)
    private val harness = FakePspTransactionHarness()

    @BeforeEach
    fun clean() = FakePspTestServer.reset()

    @AfterEach
    fun cleanAfter() = FakePspTestServer.reset()

    private fun shape(
        run: ReconciliationRunView,
        items: List<ReconciliationItemView>,
    ) = listOf(run.transactionCount, run.outOfScopeCount, run.matchedCount, run.divergenceCount) to
        items.map { listOf(it.result, it.providerReference, it.providerAmount, it.recordedAmount, it.divergenceKey) }

    @Test
    fun `the same transactions read by the port and by the CSV statement give the same stored result`() {
        val day = support.day(180)
        val matchedPix = support.newEndToEndId()
        val mismatchPix = support.newEndToEndId()
        val unknownPix = support.newEndToEndId()
        val noTxidPix = support.newEndToEndId()
        val ourOnlyPix = support.newEndToEndId()
        support.pix(matchedPix, "150.00", support.at(day, 13, 5))
        support.pix(mismatchPix, "80.00", support.at(day, 13, 10))
        support.pix(ourOnlyPix, "33.00", support.at(day, 14, 0))
        support.smartPosSale("PAY0001", "300.00", support.at(day, 15, 0))
        stubProvider(
            listOf(
                FakePspTransactionHarness.pixItem(
                    matchedPix,
                    "150.00",
                    support.at(day, 13, 5).toString(),
                    "TXID0000000000000000000001",
                ),
                FakePspTransactionHarness.pixItem(
                    mismatchPix,
                    "80.50",
                    support.at(day, 13, 10).toString(),
                    "TXID0000000000000000000002",
                ),
                FakePspTransactionHarness.pixItem(unknownPix, "20.00", support.at(day, 13, 15).toString()),
                FakePspTransactionHarness.pixItem(noTxidPix, "21.00", support.at(day, 13, 16).toString()),
            ),
            listOf(
                FakePspTransactionHarness.cardItem("PAY0001", "approved", "300.00", support.at(day, 15, 0).toString()),
                FakePspTransactionHarness.cardItem("PAY0002", "refunded", "120.00", support.at(day, 16, 0).toString()),
            ),
        )
        val window = support.service.window(request(day))
        val fromPort =
            harness.provider.transactions(window.extendedStart, window.extendedEnd, UuidV7.generate().toString())

        val byPort = support.reconcile(request(day), fromPort, ReconciliationSource.PROVIDER)
        val byCsv =
            support.reconcile(
                request(day, "default"),
                parse(fromPort).transactions,
                ReconciliationSource.STATEMENT,
            )

        byPort.transactionCount shouldBe 6
        byPort.matchedCount shouldBe 2
        support.items(byPort).map { it.result } shouldContainExactlyInAnyOrder
            listOf(
                ReconciliationResult.AMOUNT_MISMATCH,
                ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
            )
        shape(byCsv, support.items(byCsv)).second shouldContainExactlyInAnyOrder
            shape(byPort, support.items(byPort)).second
        shape(byCsv, emptyList()).first shouldBe shape(byPort, emptyList()).first
    }

    private fun request(
        day: LocalDate,
        format: String? = null,
    ) = ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day, statementFormat = format)

    private fun stubProvider(
        pix: List<String>,
        cards: List<String>,
    ) {
        harness.stubPixPage(0, 1, pix)
        harness.stubCardPage(0, cards.size, cards)
    }

    /** O extrato CSV do conjunto, lido pelo analisador no formato padrão (mais a coluna da referência nossa). */
    private fun parse(transactions: List<ProviderTransaction>) =
        StatementCsvParser().parse(
            PaymentsProperties.StatementFormat(ourReference = "ourReference"),
            (
                "kind,reference,amount,occurredAt,ourReference\n" +
                    transactions.joinToString("") {
                        "${it.kind},${it.reference},${it.amount},${it.occurredAt},${it.ourReference.orEmpty()}\n"
                    }
            ).toByteArray(),
            support.zone,
        )
}
