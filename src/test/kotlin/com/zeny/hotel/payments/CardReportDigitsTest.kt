package com.zeny.hotel.payments

import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * No terminal e no adquirente do reporte TEF vale a regra do M3 para o NSU: no máximo 12 dígitos no total, com qualquer
 * separador (RNF-10): o PAN com `_` ou `-` entre os grupos, ou com o CVV colado, nunca chega à transação gravada.
 */
class CardReportDigitsTest {
    private fun terminal(value: String) = CardReport(terminalId = value, amount = Money.of("1.00"), approved = false)

    private fun acquirer(value: String) =
        CardReport(terminalId = "T1", acquirer = value, amount = Money.of("1.00"), approved = false)

    @Test
    fun `more than 12 digits in total are refused in terminalId and acquirer, whatever the separator`() {
        listOf("4111_1111_1111_1111", "4111-1111-1111-1111123", "123456789012-1234567890").forEach { value ->
            mapOf(
                "terminalId" to { terminal(value) },
                "acquirer" to { acquirer(value.replace('-', '_')) },
            ).forEach { (field, build) ->
                withClue("$field $value") {
                    val failure = shouldThrow<InvalidInputException> { build() }
                    failure.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
                    failure.violations.single().field shouldBe field
                    failure.message shouldNotContain "4111"
                }
            }
        }
    }

    @Test
    fun `a terminal with 12 digits split by separators is accepted`() {
        terminal("1234-5678-9012").terminalId shouldBe "1234-5678-9012"
        acquirer("1234_5678_9012").acquirer shouldBe "1234_5678_9012"
    }
}
