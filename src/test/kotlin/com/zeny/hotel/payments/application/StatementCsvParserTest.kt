package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.infrastructure.PaymentsProperties.StatementFormat
import com.zeny.hotel.shared.Money
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

/** O extrato CSV (D3 da E05 do M7): os dois formatos, os recortes de escopo e as recusas do arquivo inteiro. */
class StatementCsvParserTest {
    private val parser = StatementCsvParser()
    private val zone = ZoneId.of("America/Sao_Paulo")
    private val default = StatementFormat()

    private val e2e1 = "E12345678202612011005abcdefghijk"
    private val e2e2 = "E12345678202612011010abcdefghijl"

    private val semicolon =
        StatementFormat(
            delimiter = ";",
            fixedKind = ProviderTransactionKind.CARD,
            reference = "NSU",
            amount = "Valor",
            occurredAt = "Data",
            terminal = "Terminal",
            authorization = "Autorizacao",
            decimalSeparator = ",",
            occurredAtPattern = "dd/MM/yyyy HH:mm:ss",
            rowFilterColumn = "Situacao",
            rowFilterValues = setOf("APROVADA"),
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
    fun `formato padrao com BOM, CRLF e linha final em branco`() {
        val text =
            "kind,reference,amount,occurredAt\r\n" +
                "PIX,$e2e1,150.00,2026-12-01T13:05:00.123Z\r\n" +
                "CARD,pay0001,300.5,2026-12-01T10:00:00-03:00\r\n\r\n"

        val parsed = parse(text)

        parsed.outOfScope shouldBe 0
        parsed.transactions shouldContainExactly
            listOf(
                ProviderTransaction(
                    ProviderTransactionKind.PIX,
                    e2e1,
                    Money.of("150.00"),
                    Instant.parse("2026-12-01T13:05:00.123Z"),
                ),
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    "PAY0001",
                    Money.of("300.50"),
                    Instant.parse("2026-12-01T13:00:00Z"),
                ),
            )
    }

    @Test
    fun `formato com ponto e virgula, virgula decimal e horario sem deslocamento no fuso do hotel`() {
        val text =
            "Situacao;NSU;Valor;Data;Terminal;Autorizacao;Extra\n" +
                "APROVADA; 00a12 ;1234,56;01/12/2026 10:00:00;POS-1;ab12;x\n" +
                "CANCELADA;00a13;10,00;01/12/2026 11:00:00;POS-1;ab13;x\n" +
                "APROVADA;00a14;7;01/12/2026 12:00:00;;;x\n"

        val parsed = parse(text, semicolon)

        parsed.outOfScope shouldBe 1
        parsed.transactions shouldContainExactly
            listOf(
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    "00A12",
                    Money.of("1234.56"),
                    Instant.parse("2026-12-01T13:00:00Z"),
                    terminal = "POS-1",
                    authorization = "AB12",
                ),
                ProviderTransaction(
                    ProviderTransactionKind.CARD,
                    "00A14",
                    Money.of("7"),
                    Instant.parse("2026-12-01T15:00:00Z"),
                ),
            )
    }

    @Test
    fun `coluna opcional de referencia nossa do Pix`() {
        val format = default.copy(ourReference = "ourReference")
        val txid = "TXID0000000000000000000001"

        val parsed =
            parse(
                "kind,reference,amount,occurredAt,ourReference\n" +
                    "PIX,$e2e1,1.00,2026-12-01T13:05:00Z,$txid\n" +
                    "PIX,$e2e2,2.00,2026-12-01T13:06:00Z,\n",
                format,
            )

        parsed.transactions.map { it.ourReference } shouldContainExactly listOf(txid, null)
    }

    @Test
    fun `cabecalho diferente do formato recusa o arquivo com o motivo`() {
        problems("tipo,reference,amount,occurredAt\nPIX,$e2e1,1.00,2026-12-01T13:05:00Z\n") shouldContainExactly
            listOf(StatementProblem(1, StatementProblemReason.HEADER))
    }

    @Test
    fun `arquivo vazio recusa o cabecalho`() {
        problems("") shouldContainExactly listOf(StatementProblem(1, StatementProblemReason.HEADER))
    }

    @Test
    fun `valor, tipo, referencia e horario invalidos apontam a linha e o motivo`() {
        val text =
            "kind,reference,amount,occurredAt\n" +
                "PIX,$e2e1,abc,2026-12-01T13:05:00Z\n" +
                "BOLETO,$e2e1,1.00,2026-12-01T13:05:00Z\n" +
                "PIX,curto,1.00,2026-12-01T13:05:00Z\n" +
                "PIX,$e2e1,1.00,01/12/2026\n" +
                "PIX,$e2e1,1.005,2026-12-01T13:05:00Z\n"

        problems(text) shouldContainExactly
            listOf(
                StatementProblem(2, StatementProblemReason.AMOUNT),
                StatementProblem(3, StatementProblemReason.KIND),
                StatementProblem(4, StatementProblemReason.REFERENCE),
                StatementProblem(5, StatementProblemReason.OCCURRED_AT),
                StatementProblem(6, StatementProblemReason.AMOUNT),
            )
    }

    @Test
    fun `valor zero ou negativo e linha fora do filtro ficam fora do escopo`() {
        val text =
            "kind,reference,amount,occurredAt\n" +
                "PIX,$e2e1,0.00,2026-12-01T13:05:00Z\n" +
                "PIX,$e2e2,-5.00,2026-12-01T13:06:00Z\n" +
                "PIX,$e2e2,5.00,2026-12-01T13:06:00Z\n"

        val parsed = parse(text)

        parsed.outOfScope shouldBe 2
        parsed.transactions.map { it.reference } shouldContainExactly listOf(e2e2)
    }

    @Test
    fun `numero de cartao em coluna nao mapeada recusa o arquivo sem ecoar a celula`() {
        val pan = "4111111111111111"
        val text = "kind,reference,amount,occurredAt,Cartao\nPIX,$e2e1,1.00,2026-12-01T13:05:00Z,$pan\n"

        val failure = shouldThrow<StatementInvalidException> { parse(text) }

        failure.problems shouldContainExactly listOf(StatementProblem(2, StatementProblemReason.CARD_NUMBER))
        failure.message.orEmpty() shouldNotContain pan
        failure.problems.toString() shouldNotContain pan
    }

    @Test
    fun `numero de cartao com espacos em linha fora do filtro tambem recusa o arquivo`() {
        val text =
            "Situacao;NSU;Valor;Data;Obs\n" +
                "CANCELADA;1;1,00;01/12/2026 10:00:00;4111 1111 1111 1111\n"

        problems(text, semicolon.copy(terminal = null, authorization = null)) shouldContainExactly
            listOf(StatementProblem(2, StatementProblemReason.CARD_NUMBER))
    }

    @Test
    fun `numero mascarado e aceito`() {
        val text = "kind,reference,amount,occurredAt,Cartao\nPIX,$e2e1,1.00,2026-12-01T13:05:00Z,************1234\n"

        parse(text).transactions.size shouldBe 1
    }

    @Test
    fun `referencia de cartao com cara de numero de cartao e recusada`() {
        val text = "kind,reference,amount,occurredAt\nCARD,4111111111111111,1.00,2026-12-01T13:05:00Z\n"

        problems(text) shouldContainExactly listOf(StatementProblem(2, StatementProblemReason.CARD_NUMBER))
    }

    @Test
    fun `mais de 5000 linhas recusa o arquivo`() {
        val rows = (1..5001).joinToString("") { "CARD,N$it,1.00,2026-12-01T13:05:00Z\n" }

        problems("kind,reference,amount,occurredAt\n$rows") shouldContainExactly
            listOf(StatementProblem(0, StatementProblemReason.TOO_LARGE))
    }

    @Test
    fun `5000 linhas passam`() {
        val rows = (1..5000).joinToString("") { "CARD,N$it,1.00,2026-12-01T13:05:00Z\n" }

        parse("kind,reference,amount,occurredAt\n$rows").transactions.size shouldBe 5000
    }

    @Test
    fun `mais de 1 MB recusa o arquivo sem ler o resto`() {
        val big = ByteArray(1_048_577) { 'a'.code.toByte() }

        val failure = shouldThrow<StatementInvalidException> { parser.parse(default, big, zone) }

        failure.problems shouldContainExactly listOf(StatementProblem(0, StatementProblemReason.TOO_LARGE))
    }
}
