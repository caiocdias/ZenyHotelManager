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
 * O reporte do terminal TEF no domínio (D1 e D3 da E03 do M7): normaliza (maiúsculas, sem espaços nas pontas), confere
 * os formatos do M3 e recusa o texto que parece um número de cartão em qualquer campo (RNF-10).
 */
class CardReportTest {
    private val amount = Money.of("10.00")

    @Suppress("LongParameterList") // um campo de cada vez muda, o resto é válido
    private fun report(
        terminalId: String = "T1",
        acquirer: String? = null,
        nsu: String? = "A1",
        authorizationCode: String? = null,
        brand: String? = null,
        last4: String? = null,
        amount: Money = this.amount,
        approved: Boolean = true,
        declineCode: String? = null,
    ) = CardReport(terminalId, acquirer, nsu, authorizationCode, brand, last4, amount, approved, declineCode)

    @Test
    fun `the report is normalized`() {
        val report =
            CardReport(
                terminalId = " t-01 ",
                acquirer = " stone ",
                nsu = " ab12 ",
                authorizationCode = " x9 ",
                brand = "  visa   electron ",
                last4 = " 1234 ",
                amount = amount,
                approved = true,
            )

        report.terminalId shouldBe "T-01"
        report(terminalId = "t-01").terminalId shouldBe "T-01"
        report.acquirer shouldBe "STONE"
        report.nsu shouldBe "AB12"
        report.authorizationCode shouldBe "X9"
        report.brand shouldBe "VISA ELECTRON"
        report.last4 shouldBe "1234"
    }

    @Test
    fun `blank optional texts become null`() {
        val report =
            CardReport(
                terminalId = "T1",
                acquirer = " ",
                nsu = "",
                brand = "  ",
                amount = amount,
                approved = false,
                declineCode = " ",
            )

        report.acquirer shouldBe null
        report.nsu shouldBe null
        report.brand shouldBe null
        report.declineCode shouldBe null
    }

    @Test
    fun `a text that looks like a card number is refused in every field with CARD_NUMBER_NOT_ACCEPTED`() {
        val pan = "4111 1111 1111 1111"
        val fields =
            mapOf<String, () -> CardReport>(
                "terminalId" to { CardReport(terminalId = pan, amount = amount, approved = false) },
                "acquirer" to { CardReport(terminalId = "T1", acquirer = pan, amount = amount, approved = false) },
                "nsu" to { CardReport(terminalId = "T1", nsu = pan, amount = amount, approved = true) },
                "authorizationCode" to {
                    CardReport(
                        terminalId = "T1",
                        nsu = "A1",
                        authorizationCode = "4111111111111111",
                        amount = amount,
                        approved = true,
                    )
                },
                "brand" to { CardReport(terminalId = "T1", nsu = "A1", brand = pan, amount = amount, approved = true) },
                "last4" to { CardReport(terminalId = "T1", nsu = "A1", last4 = pan, amount = amount, approved = true) },
                "declineCode" to {
                    CardReport(
                        terminalId = "T1",
                        declineCode = pan,
                        amount = amount,
                        approved = false,
                    )
                },
            )

        fields.forEach { (field, build) ->
            withClue(field) {
                val failure = shouldThrow<InvalidInputException> { build() }
                failure.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
                failure.violations.single().field shouldBe field
                failure.message shouldNotContain "4111"
            }
        }
    }

    @Test
    fun `formats outside the M3 rules are refused with PAYMENT_INTENT_INVALID and the field`() {
        val invalid =
            listOf<Pair<String, () -> CardReport>>(
                "terminalId" to { report(terminalId = "T 1") },
                "terminalId" to { report(terminalId = "T".repeat(TOO_LONG_TERMINAL)) },
                "nsu" to { report(nsu = "A".repeat(TOO_LONG_REFERENCE)) },
                "nsu" to { report(nsu = "A-1") },
                "nsu" to { report(nsu = "A1234567890123") },
                "nsu" to { report(nsu = null) },
                "authorizationCode" to { report(authorizationCode = "1234567890123") },
                "acquirer" to { report(acquirer = "ST ONE") },
                "brand" to { report(brand = "VISA1") },
                "last4" to { report(last4 = "123") },
                "declineCode" to { report(approved = false, declineCode = "1234567") },
                "declineCode" to { report(declineCode = "51") },
                "amount" to { report(amount = Money.ZERO) },
            )

        invalid.forEach { (field, build) ->
            withClue(field) {
                val failure = shouldThrow<InvalidInputException> { build() }
                failure.code shouldBe PaymentsErrorCodes.PAYMENT_INTENT_INVALID
                failure.violations.single().field shouldBe field
            }
        }
    }

    @Test
    fun `the toString shows neither the NSU nor the authorization`() {
        val report =
            CardReport(
                terminalId = "T1",
                nsu = "SECRET9",
                authorizationCode = "AUTHX1",
                amount = amount,
                approved = true,
            )

        report.toString() shouldNotContain "SECRET9"
        report.toString() shouldNotContain "AUTHX1"
    }

    private companion object {
        const val TOO_LONG_TERMINAL = 33
        const val TOO_LONG_REFERENCE = 21
    }
}
