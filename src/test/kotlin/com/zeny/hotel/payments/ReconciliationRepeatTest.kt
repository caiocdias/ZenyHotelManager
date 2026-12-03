package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant

/**
 * Duas execuções do mesmo período (D6 e D7 da E05 do M7): a divergência resolvida na primeira aparece resolvida na
 * segunda, e a venda TEF conferida na primeira não volta como `TEF_UNVERIFIED_UNMATCHED` mesmo que a segunda não a
 * ache.
 */
@IntegrationTest
class ReconciliationRepeatTest(
    @Autowired jdbc: JdbcClient,
    @Autowired hotel: HotelApi,
    @Autowired service: ReconciliationService,
    @Autowired private val store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)

    @Test
    fun `a divergence resolved by the first run shows as resolved in the second`() {
        val day = support.day(50)
        val request = ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day)
        support.pix(support.newEndToEndId(), "100.00", support.at(day, 12, 0))
        val orphan = support.newEndToEndId()
        val first = support.reconcile(request, listOf(support.pixTransaction(orphan, "20.00", support.at(day, 13, 0))))
        val firstItems = support.items(first)
        firstItems.size shouldBe 2
        firstItems.forEach { it.resolution.shouldBeNull() }
        val chosen = firstItems.single { it.result == ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT }
        val resolvedAt = Instant.parse("2026-12-03T12:00:00Z")
        val by = UserId(UuidV7.generate())

        store.addResolution(UuidV7.generate(), chosen.id, "Pix recebido na conta errada, conferido.", by, resolvedAt)
        val second = support.reconcile(request, listOf(support.pixTransaction(orphan, "20.00", support.at(day, 13, 0))))

        val secondItems = support.items(second)
        secondItems.size shouldBe 2
        val again = secondItems.single { it.result == ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT }
        again.divergenceKey shouldBe chosen.divergenceKey
        again.resolution.shouldNotBeNull().let {
            it.itemId shouldBe chosen.id
            it.reason shouldBe "Pix recebido na conta errada, conferido."
            it.resolvedBy shouldBe by.value
        }
        secondItems.single { it.result == ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION }.resolution.shouldBeNull()
        shouldThrow<DuplicateKeyException> {
            store.addResolution(UuidV7.generate(), again.id, "Outra ciência da mesma divergência.", by, resolvedAt)
        }
    }

    @Test
    fun `a TEF sale verified by the first run does not come back as unmatched when the second does not find it`() {
        val day = support.day(51)
        val request = ReconciliationRequest(PaymentProviderCode.TEF, "STONE", day, day, statementFormat = "default")
        val nsu = support.newNsu()
        support.tefSale(nsu, "90.00", support.at(day, 12, 0))
        val first = support.reconcile(request, listOf(support.cardTransaction(nsu, "90.00", support.at(day, 12, 1))))
        first.matchedCount shouldBe 1
        first.divergenceCount shouldBe 0

        val second = support.reconcile(request, emptyList())

        second.matchedCount shouldBe 0
        second.divergenceCount shouldBe 0
        support.items(second).shouldBeEmpty()
    }

    @Test
    fun `a TEF sale never verified is unmatched in every run until a run matches it`() {
        val day = support.day(52)
        val request = ReconciliationRequest(PaymentProviderCode.TEF, "STONE", day, day, statementFormat = "default")
        val nsu = support.newNsu()
        support.tefSale(nsu, "90.00", support.at(day, 12, 0))

        repeat(2) { _ ->
            support.items(support.reconcile(request, emptyList())).map { it.result } shouldBe
                listOf(ReconciliationResult.TEF_UNVERIFIED_UNMATCHED)
        }
        support
            .reconcile(
                request,
                listOf(support.cardTransaction(nsu, "90.00", support.at(day, 12, 1))),
            ).matchedCount shouldBe
            1
        support.items(support.reconcile(request, emptyList())).shouldBeEmpty()
    }
}
