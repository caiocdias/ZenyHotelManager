package com.zeny.hotel.payments

import com.zeny.hotel.shared.Money
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * O número de cartão seguido do CVV (19 dígitos, sem Luhn válido) nos campos do reporte TEF que aceitam dígitos
 * (RNF-10, Riscos da E03 do M7). Só domínio, sem banco: um reporte aceito gravaria o PAN numa tabela *append-only*.
 */
class CardReportPanSuffixTest {
    private val pan = "4111111111111111123"

    @Test
    fun `a card number followed by the CVV is refused in terminalId and acquirer`() {
        val accepted = mutableListOf<String>()
        listOf(
            "terminalId" to { CardReport(terminalId = pan, amount = Money.of("1.00"), approved = false) },
            "acquirer" to {
                CardReport(terminalId = "T1", acquirer = pan, amount = Money.of("1.00"), approved = false)
            },
        ).forEach { (field, build) ->
            if (runCatching { build() }.isSuccess) accepted += field
        }

        withClue("campos que aceitaram o PAN com CVV: $accepted") { accepted shouldBe emptyList() }
    }
}
