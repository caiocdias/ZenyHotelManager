package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.infrastructure.PaymentsProperties.StatementFormat
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.ZoneId

/**
 * Ataque do testador ao extrato CSV (D1 e D3 da E05 do M7): aspas, aspa sem fechar, número de cartão dentro de uma
 * célula entre aspas, separador decimal errado ou de milhar, valor zero com sinal.
 */
class StatementCsvParserAttackTest {
    private val parser = StatementCsvParser()
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val default = StatementFormat()
    private val e2e = "E12345678202612011005abcdefghijk"
    private val header = "kind,reference,amount,occurredAt,Obs\n"
    private val at = "2026-12-01T13:05:00Z"

    private val commaDecimal =
        StatementFormat(
            delimiter = ";",
            fixedKind = ProviderTransactionKind.CARD,
            reference = "NSU",
            amount = "Valor",
            occurredAt = "Data",
            decimalSeparator = ",",
            occurredAtPattern = "dd/MM/yyyy HH:mm:ss",
        )

    private fun parse(
        text: String,
        format: StatementFormat = default,
    ) = parser.parse(format, text.toByteArray(), zone)

    private fun problems(
        text: String,
        format: StatementFormat = default,
    ) = shouldThrow<StatementInvalidException> { parse(text, format) }.problems

    @Test
    fun `a quoted cell with the delimiter and a doubled quote is one cell`() {
        val parsed = parse("$header\"PIX\",$e2e,\"1.00\",$at,\"obs, com \"\"aspas\"\"\"\n")

        parsed.transactions.map { it.reference to it.amount } shouldContainExactly listOf(e2e to Money.of("1.00"))
    }

    @Test
    fun `an unterminated quote or a quoted line break refuses the line as HEADER, never another exception`() {
        problems("${header}PIX,$e2e,1.00,$at,\"aberta\nfecha\"\n") shouldContainExactly
            listOf(
                StatementProblem(2, StatementProblemReason.HEADER),
                StatementProblem(3, StatementProblemReason.HEADER),
            )
    }

    @Test
    fun `a card number inside a quoted cell with the delimiter refuses the file without the number`() {
        val pan = "4111111111111111"
        val failure = shouldThrow<StatementInvalidException> { parse("${header}PIX,$e2e,1.00,$at,\"cartão, $pan\"\n") }

        failure.problems shouldContainExactly listOf(StatementProblem(2, StatementProblemReason.CARD_NUMBER))
        failure.message.orEmpty() shouldNotContain pan
    }

    @Test
    fun `with a comma decimal separator a dot amount and a thousands separator are refused`() {
        val text =
            "NSU;Valor;Data\n" +
                "A1;10.50;01/12/2026 10:00:00\n" +
                "A2;1.234,56;01/12/2026 10:00:00\n" +
                "A3;10,5;01/12/2026 10:00:00\n"

        val failure = shouldThrow<StatementInvalidException> { parse(text, commaDecimal) }

        failure.problems shouldContainExactly
            listOf(
                StatementProblem(2, StatementProblemReason.AMOUNT),
                StatementProblem(3, StatementProblemReason.AMOUNT),
            )
    }

    @Test
    fun `a comma amount equals the same dot amount and a signed zero is out of scope`() {
        val parsed =
            parse(
                "NSU;Valor;Data\nA1;10,5;01/12/2026 10:00:00\nA2;-0,00;01/12/2026 10:00:00\nA3;0;01/12/2026 10:00:00\n",
                commaDecimal,
            )

        parsed.transactions.single().amount shouldBe Money.of("10.50")
        parsed.outOfScope shouldBe 2
    }

    @Test
    fun `a dot decimal with three places or a plus sign is refused`() {
        problems("${header}PIX,$e2e,1.005,$at,\nPIX,$e2e,+1.00,$at,\n") shouldContainExactly
            listOf(
                StatementProblem(2, StatementProblemReason.AMOUNT),
                StatementProblem(3, StatementProblemReason.AMOUNT),
            )
    }
}
