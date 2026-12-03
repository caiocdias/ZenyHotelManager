package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.FakePspTestServer
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.StatementCsvParser
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

/** O mesmo conjunto, pela porta e pelo extrato CSV, dá listas iguais (D1 a D3 da E05 do M7). */
class StatementEquivalenceTest {
    private val harness = FakePspTransactionHarness()

    @BeforeEach
    fun clean() = FakePspTestServer.reset()

    @AfterEach
    fun cleanAfter() = FakePspTestServer.reset()

    private fun csvOf(transactions: List<ProviderTransaction>): String =
        "kind,reference,amount,occurredAt,ourReference\n" +
            transactions.joinToString("") {
                "${it.kind},${it.reference},${it.amount},${it.occurredAt},${it.ourReference.orEmpty()}\n"
            }

    @Test
    fun `o conjunto servido pelo WireMock e escrito em CSV da listas iguais`() {
        FakePspTransactionHarness.stubSample(harness)
        val fromPort =
            harness.provider.transactions(
                Instant.parse("2026-12-01T03:00:00Z"),
                Instant.parse("2026-12-02T03:00:00Z"),
                "0193f7a2-1111-7000-8000-000000000006",
            )

        val format = PaymentsProperties.StatementFormat(ourReference = "ourReference")
        val fromCsv =
            StatementCsvParser().parse(format, csvOf(FakePspTransactionHarness.SAMPLE).toByteArray(), ZoneId.of("UTC"))

        fromCsv.outOfScope shouldBe 0
        fromCsv.transactions shouldContainExactly fromPort
    }
}
