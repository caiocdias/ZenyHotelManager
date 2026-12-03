package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.shared.Money
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * A classificação da conciliação (D4 a D6 da E05 do M7) sobre dados falsos: os quatro tipos de divergência e o casado
 * (juntos e um por tipo), o casamento do Smart POS e do TEF (com o desempate e a falha fechada) e a chave da
 * divergência.
 */
class ReconciliationClassificationTest {
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val day = LocalDate.parse("2026-12-01")
    private val noon = day.atTime(12, 0).atZone(zone).toInstant()
    private val fakePsp = PaymentProviderCode("FAKE_PSP")
    private val window =
        day.atStartOfDay(zone).toInstant().let { start ->
            val end = day.plusDays(1).atStartOfDay(zone).toInstant()
            val tolerance = Duration.ofMinutes(15)
            ReconciliationWindow(start, end, start - tolerance, end + tolerance, zone)
        }

    private fun request(
        provider: PaymentProviderCode = fakePsp,
        acquirer: String? = null,
        includeUnassigned: Boolean = false,
    ) = ReconciliationRequest(provider, acquirer, day, day, includeUnassigned)

    private fun pix(
        e2e: String,
        amount: String = "100.00",
        at: Instant = noon,
    ) = RecordedPayment(
        ProviderTransactionKind.PIX,
        e2e,
        UUID.randomUUID(),
        null,
        Money.of(amount),
        at,
        null,
        null,
        tef = false,
        acquirerAssigned = true,
        alreadyReconciled = false,
    )

    @Suppress("LongParameterList") // um campo de cada vez muda, o resto é válido
    private fun card(
        key: String,
        amount: String = "100.00",
        terminal: String? = "T-01",
        authorization: String? = null,
        tef: Boolean = false,
        acquirerAssigned: Boolean = true,
        alreadyReconciled: Boolean = false,
        at: Instant = noon,
    ) = RecordedPayment(
        ProviderTransactionKind.CARD,
        key,
        UUID.randomUUID(),
        UUID.randomUUID(),
        Money.of(amount),
        at,
        terminal,
        authorization,
        tef,
        acquirerAssigned,
        alreadyReconciled,
    )

    private fun theirsPix(
        e2e: String,
        amount: String = "100.00",
        at: Instant = noon,
        txid: String? = "TXID0000000000000000000001",
    ) = ProviderTransaction(ProviderTransactionKind.PIX, e2e, Money.of(amount), at, txid)

    private fun theirsCard(
        reference: String,
        amount: String = "100.00",
        terminal: String? = null,
        authorization: String? = null,
        at: Instant = noon,
    ) = ProviderTransaction(
        ProviderTransactionKind.CARD,
        reference,
        Money.of(amount),
        at,
        terminal = terminal,
        authorization = authorization,
    )

    private fun classify(
        recorded: List<RecordedPayment>,
        provided: List<ProviderTransaction>,
        request: ReconciliationRequest = request(),
    ) = ReconciliationClassifier.classify(recorded, provided, request, window)

    private fun List<ReconciliationItemDraft>.results() = map { it.result }

    @Test
    fun `the five results at once and each one alone`() {
        val matched = pix(E2E_1)
        val mismatch = pix(E2E_2, "50.00")
        val orphan = pix(E2E_3)
        val items =
            classify(
                listOf(matched, mismatch, orphan),
                listOf(
                    theirsPix(E2E_1),
                    theirsPix(E2E_2, "55.00"),
                    theirsPix(E2E_4),
                    theirsPix(E2E_5, txid = null),
                ),
            )

        items.results() shouldContainExactlyInAnyOrder
            listOf(
                ReconciliationResult.MATCHED,
                ReconciliationResult.AMOUNT_MISMATCH,
                ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
            )
        items.single { it.result == ReconciliationResult.MATCHED }.divergenceKey shouldBe null
        items.single { it.result == ReconciliationResult.AMOUNT_MISMATCH }.divergenceKey shouldBe
            "v1:AMOUNT_MISMATCH:${mismatch.intentId}"
        items.single { it.result == ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION }.divergenceKey shouldBe
            "v1:PAYMENT_WITHOUT_TRANSACTION:${orphan.intentId}"
        // O Pix sem txid também é transação sem pagamento: o endToEndId basta.
        items
            .filter {
                it.result == ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT
            }.map { it.provider?.reference } shouldContainExactlyInAnyOrder
            listOf(E2E_4, E2E_5)
    }

    @Test
    fun `a Pix matched by the endToEndId with the same amount is MATCHED`() {
        classify(listOf(pix(E2E_1)), listOf(theirsPix(E2E_1))).results() shouldBe listOf(ReconciliationResult.MATCHED)
    }

    @Test
    fun `a Pix with another amount is AMOUNT_MISMATCH and compares Money by equality`() {
        classify(listOf(pix(E2E_1, "100.00")), listOf(theirsPix(E2E_1, "100.01"))).results() shouldBe
            listOf(ReconciliationResult.AMOUNT_MISMATCH)
    }

    @Test
    fun `a succeeded intent with no transaction is PAYMENT_WITHOUT_TRANSACTION`() {
        classify(listOf(pix(E2E_1)), emptyList()).results() shouldBe
            listOf(ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION)
    }

    @Test
    fun `a transaction with no intent, and a Pix with no txid, are TRANSACTION_WITHOUT_PAYMENT`() {
        classify(emptyList(), listOf(theirsPix(E2E_1), theirsPix(E2E_2, txid = null))).results() shouldBe
            listOf(ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT, ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT)
    }

    @Test
    fun `a TEF sale with no pair is TEF_UNVERIFIED_UNMATCHED`() {
        classify(
            listOf(card("NSU1", tef = true)),
            emptyList(),
            request(PaymentProviderCode.TEF, "STONE"),
        ).results() shouldBe listOf(ReconciliationResult.TEF_UNVERIFIED_UNMATCHED)
    }

    @Test
    fun `a Smart POS sale is matched by the provider payment id`() {
        val items = classify(listOf(card("PAY0001")), listOf(theirsCard("PAY0001")))

        items.results() shouldBe listOf(ReconciliationResult.MATCHED)
        items.single().recorded?.cardTransactionId shouldNotBe null
    }

    @Test
    fun `the same NSU in two terminals is told apart by the terminal`() {
        val first = card("NSU1", terminal = "T-01", tef = true)
        val second = card("NSU1", terminal = "T-02", tef = true, amount = "70.00")

        val items =
            classify(
                listOf(first, second),
                listOf(theirsCard("NSU1", terminal = "T-02", amount = "70.00"), theirsCard("NSU1", terminal = "T-01")),
                request(PaymentProviderCode.TEF, "STONE"),
            )

        items.results() shouldBe listOf(ReconciliationResult.MATCHED, ReconciliationResult.MATCHED)
        items.map { it.recorded?.cardTransactionId } shouldContainExactlyInAnyOrder
            listOf(first.cardTransactionId, second.cardTransactionId)
    }

    @Test
    fun `the same NSU twice with the same terminal is told apart by the authorization`() {
        val first = card("NSU1", authorization = "AUTH01", tef = true)
        val second = card("NSU1", authorization = "AUTH02", tef = true)

        val items =
            classify(
                listOf(first, second),
                listOf(
                    theirsCard("NSU1", terminal = "T-01", authorization = "AUTH02"),
                    theirsCard("NSU1", terminal = "T-01", authorization = "AUTH01"),
                ),
                request(PaymentProviderCode.TEF, "STONE"),
            )

        items.results() shouldBe listOf(ReconciliationResult.MATCHED, ReconciliationResult.MATCHED)
    }

    @Test
    fun `an ambiguous key with no tiebreaker pairs nothing and everything is a divergence`() {
        val items =
            classify(
                listOf(card("NSU1", tef = true), card("NSU1", tef = true)),
                listOf(theirsCard("NSU1"), theirsCard("NSU1", amount = "10.00")),
                request(PaymentProviderCode.TEF, "STONE"),
            )

        items.results() shouldContainExactlyInAnyOrder
            listOf(
                ReconciliationResult.TEF_UNVERIFIED_UNMATCHED,
                ReconciliationResult.TEF_UNVERIFIED_UNMATCHED,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
                ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
            )
    }

    @Test
    fun `a TEF sale with no acquirer and no pair is a divergence only with includeUnassigned`() {
        val sale = card("NSU1", tef = true, acquirerAssigned = false)

        classify(listOf(sale), emptyList(), request(PaymentProviderCode.TEF, "STONE")).shouldBeEmpty()
        classify(listOf(sale), emptyList(), request(PaymentProviderCode.TEF, "STONE", includeUnassigned = true))
            .results() shouldBe listOf(ReconciliationResult.TEF_UNVERIFIED_UNMATCHED)
        // Com par, casa mesmo sem adquirente e sem o pedido.
        classify(listOf(sale), listOf(theirsCard("NSU1")), request(PaymentProviderCode.TEF, "STONE"))
            .results() shouldBe listOf(ReconciliationResult.MATCHED)
    }

    @Test
    fun `a TEF sale already verified by an earlier run is not an unmatched divergence`() {
        classify(
            listOf(card("NSU1", tef = true, alreadyReconciled = true)),
            emptyList(),
            request(PaymentProviderCode.TEF, "STONE"),
        ).shouldBeEmpty()
    }

    @Test
    fun `the same NSU in two acquirers and in two dates are different divergence keys`() {
        val reference = "NSU1"
        val at = noon
        val stone = key(PaymentProviderCode.TEF, "STONE", reference, at)

        stone shouldBe "v1:TRANSACTION_WITHOUT_PAYMENT:TEF:STONE:CARD:NSU1:2026-12-01"
        key(PaymentProviderCode.TEF, "CIELO", reference, at) shouldNotBe stone
        key(PaymentProviderCode.TEF, "STONE", reference, at.plus(Duration.ofDays(1))) shouldNotBe stone
        // A data é a local do hotel: 23:30 do dia 1 em Sao Paulo ainda é dia 1, embora seja dia 2 em UTC.
        key(PaymentProviderCode.TEF, "STONE", reference, day.atTime(23, 30).atZone(zone).toInstant()) shouldBe stone
    }

    private fun key(
        provider: PaymentProviderCode,
        acquirer: String?,
        reference: String,
        at: Instant,
    ) = DivergenceKey.ofProvider(
        ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT,
        provider,
        acquirer,
        ProviderTransactionKind.CARD,
        reference,
        at,
        zone,
    )

    private companion object {
        const val E2E_1 = "E12345678202612011005abcdefghijk"
        const val E2E_2 = "E12345678202612011010abcdefghijl"
        const val E2E_3 = "E12345678202612011015abcdefghijm"
        const val E2E_4 = "E12345678202612011020abcdefghijn"
        const val E2E_5 = "E12345678202612011025abcdefghijo"
    }
}
