package com.zeny.hotel.payments

import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.payments.application.ReconciliationRequest
import com.zeny.hotel.payments.application.ReconciliationResult
import com.zeny.hotel.payments.application.ReconciliationService
import com.zeny.hotel.payments.application.ReconciliationStore
import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.LocalDate

/**
 * A virada do dia no fuso do hotel (D4 da E05 do M7): um Pix confirmado às 23:58 do dia D, com horário do provedor às
 * 00:01 do D+1, casa na execução do dia D e não aponta divergência nem `MATCHED` em dobro em nenhum dos dois dias; um
 * par fora da tolerância aponta; a janela ainda não fechada é recusada.
 */
@IntegrationTest
class ReconciliationMidnightTest(
    @Autowired jdbc: JdbcClient,
    @Autowired hotel: HotelApi,
    @Autowired private val service: ReconciliationService,
    @Autowired store: ReconciliationStore,
) {
    private val support = ReconciliationTestSupport(jdbc, hotel, service, store)

    private fun request(day: java.time.LocalDate) =
        ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day)

    @Test
    fun `a Pix confirmed at 23h58 and seen by the provider at 00h01 matches on day D with no divergence on D or D+1`() {
        val dayD = support.day(40)
        val next = dayD.plusDays(1)
        val e2e = support.newEndToEndId()
        support.pix(e2e, "100.00", support.at(dayD, 23, 58))
        val theirs = listOf(support.pixTransaction(e2e, "100.00", support.at(next, 0, 1)))

        val first = support.reconcile(request(dayD), theirs)
        val second = support.reconcile(request(next), theirs)

        first.matchedCount shouldBe 1
        first.divergenceCount shouldBe 0
        support.items(first).shouldBeEmpty()
        second.matchedCount shouldBe 0
        second.divergenceCount shouldBe 0
        support.items(second).shouldBeEmpty()
    }

    @Test
    fun `a pair outside the tolerance is a divergence on both days`() {
        val dayD = support.day(43)
        val next = dayD.plusDays(1)
        val e2e = support.newEndToEndId()
        support.pix(e2e, "100.00", support.at(dayD, 23, 40))
        val theirs = listOf(support.pixTransaction(e2e, "100.00", support.at(next, 0, 30)))

        val first = support.reconcile(request(dayD), theirs)
        val second = support.reconcile(request(next), theirs)

        support.items(first).map { it.result } shouldBe listOf(ReconciliationResult.PAYMENT_WITHOUT_TRANSACTION)
        support.items(second).map { it.result } shouldBe listOf(ReconciliationResult.TRANSACTION_WITHOUT_PAYMENT)
    }

    @Test
    fun `a window that has not closed yet is refused`() {
        val today = support.day(0)

        listOf(today, today.plusDays(1)).forEach { day ->
            val failure = shouldThrow<InvalidInputException> { service.window(request(day)) }
            failure.code shouldBe ErrorCodes.VALIDATION_FAILED
        }
        // Um dia já fechado pelo relógio, qualquer que seja a data operacional que outros testes do banco avançaram.
        service.window(request(LocalDate.now(support.zone).minusDays(2))).zone shouldBe support.zone
    }

    @Test
    fun `the period is validated`() {
        val day = support.day(5)
        val invalid =
            listOf(
                ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day, day.minusDays(1)),
                ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day.minusDays(31), day),
                ReconciliationRequest(PaymentProviderCode.TEF, null, day, day),
                ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), "STONE", day, day),
            )

        invalid.forEach {
            shouldThrow<InvalidInputException> { service.window(it) }.code shouldBe
                ErrorCodes.VALIDATION_FAILED
        }
        service
            .window(ReconciliationRequest(PaymentProviderCode("FAKE_PSP"), null, day.minusDays(30), day))
            .strictEnd
            .let { it > support.at(day, 0, 0) } shouldBe true
    }
}
