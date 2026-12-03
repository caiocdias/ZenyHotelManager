package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.infrastructure.PaymentsProperties.StatementFormat
import com.zeny.hotel.shared.CardNumbers
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Por que o extrato é recusado; fixos, nunca com o conteúdo da célula (RNF-10). */
enum class StatementProblemReason {
    /** Cabeçalho diferente do formato, ou linha com outra quantidade de colunas. */
    HEADER,
    KIND,
    REFERENCE,
    AMOUNT,
    OCCURRED_AT,

    /** Uma célula, em qualquer coluna, com cara de número de cartão. */
    CARD_NUMBER,

    /** Mais de 1 MB ou de 5 000 linhas. */
    TOO_LARGE,
}

/** Um problema do extrato: o número da linha (1 é o cabeçalho; 0, o arquivo inteiro) e o motivo fixo. */
data class StatementProblem(
    val line: Int,
    val reason: StatementProblemReason,
)

/** O extrato recusado inteiro: nada é gravado. A mensagem e os [problems] nunca trazem o conteúdo de uma célula. */
class StatementInvalidException(
    val problems: List<StatementProblem>,
) : RuntimeException("Extrato inválido: ${problems.size} problema(s)")

/** O que o extrato trouxe: as transações do escopo e a contagem das linhas fora dele (filtro, valor não positivo). */
data class ParsedStatement(
    val transactions: List<ProviderTransaction>,
    val outOfScope: Int,
)

/**
 * Lê o extrato CSV do adquirente num [StatementFormat] (D3 da E05 do M7), em memória, sem arquivo temporário. Recusa o
 * arquivo inteiro ([StatementInvalidException]) com o primeiro problema de cada linha: até 1 MB e 5 000 linhas; BOM
 * UTF-8, `\r\n` e linhas em branco são aceitos. Toda célula de toda linha passa pela guarda de PAN
 * ([CardNumbers.looksLikeCardNumber]), mapeada ou não, antes do filtro de linhas: uma célula com cara de número de
 * cartão recusa o extrato (um número mascarado passa). Linha com outra quantidade de colunas é `HEADER`. Valor zero ou
 * negativo e linha fora do filtro não são problema: contam em [ParsedStatement.outOfScope].
 */
@Component
class StatementCsvParser {
    @Suppress("ThrowsCount") // cada recusa do arquivo inteiro é um lançamento
    fun parse(
        format: StatementFormat,
        content: ByteArray,
        zone: ZoneId,
        tef: Boolean = false,
    ): ParsedStatement {
        if (content.size > MAX_BYTES) throw tooLarge()
        val lines =
            String(content, Charsets.UTF_8)
                .removePrefix(BOM)
                .split(LINE_BREAK)
                .withIndex()
                .filter { it.value.isNotBlank() }
        val header = lines.firstOrNull()?.let { cells(it.value, format.delimiter) }
        val columns = header?.let { columnsOf(format, it) } ?: throw invalid(StatementProblem(1, HEADER))
        if (lines.size - 1 > MAX_ROWS) throw tooLarge()
        val reader = RowReader(format, columns, zone, tef)
        val problems = mutableListOf<StatementProblem>()
        val transactions = mutableListOf<ProviderTransaction>()
        var outOfScope = 0
        for ((index, line) in lines.drop(1)) {
            if (problems.size >= MAX_PROBLEMS) break
            when (val row = reader.read(cells(line, format.delimiter))) {
                is Row.Valid -> transactions += row.transaction
                Row.OutOfScope -> outOfScope++
                is Row.Invalid -> problems += StatementProblem(index + 1, row.reason)
            }
        }
        if (problems.isNotEmpty()) throw StatementInvalidException(problems)
        return ParsedStatement(transactions, outOfScope)
    }

    private fun tooLarge() = invalid(StatementProblem(0, TOO_LARGE))

    private fun invalid(problem: StatementProblem) = StatementInvalidException(listOf(problem))

    /** O índice de cada coluna do formato no cabeçalho; `null` se falta uma, ou se um nome se repete. */
    @Suppress("ReturnCount") // cada cabeçalho que não serve é uma saída
    private fun columnsOf(
        format: StatementFormat,
        header: List<String>?,
    ): Columns? {
        val names = header?.map { it.trim() }
        if (names == null || names.toSet().size != names.size) return null
        val wanted = listOfNotNull(format.kindColumn, format.reference, format.amount, format.occurredAt)
        val optional = listOfNotNull(format.ourReference, format.terminal, format.authorization, format.rowFilterColumn)
        if ((wanted + optional).any { it !in names }) return null

        fun at(name: String?) = name?.let(names::indexOf)
        return Columns(
            width = names.size,
            kind = at(format.kindColumn),
            reference = names.indexOf(format.reference),
            amount = names.indexOf(format.amount),
            occurredAt = names.indexOf(format.occurredAt),
            ourReference = at(format.ourReference),
            terminal = at(format.terminal),
            authorization = at(format.authorization),
            rowFilter = at(format.rowFilterColumn),
        )
    }

    /** Divide a linha no [delimiter], com aspas duplas (`""` é uma aspa); aspa que não fecha devolve `null`. */
    private fun cells(
        line: String,
        delimiter: String,
    ): List<String>? {
        val separator = delimiter.single()
        val result = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val c = line[index]
            when {
                quoted && c == '"' && line.getOrNull(index + 1) == '"' -> {
                    cell.append('"')
                    index++
                }

                c == '"' -> {
                    quoted = !quoted
                }

                c == separator && !quoted -> {
                    result += cell.toString()
                    cell.clear()
                }

                else -> {
                    cell.append(c)
                }
            }
            index++
        }
        if (quoted) return null
        result += cell.toString()
        return result
    }

    @Suppress("LongParameterList") // uma posição por coluna do formato
    private class Columns(
        val width: Int,
        val kind: Int?,
        val reference: Int,
        val amount: Int,
        val occurredAt: Int,
        val ourReference: Int?,
        val terminal: Int?,
        val authorization: Int?,
        val rowFilter: Int?,
    )

    private sealed interface Row {
        data class Valid(
            val transaction: ProviderTransaction,
        ) : Row

        data object OutOfScope : Row

        data class Invalid(
            val reason: StatementProblemReason,
        ) : Row
    }

    private class RowReader(
        private val format: StatementFormat,
        private val columns: Columns,
        private val zone: ZoneId,
        private val tef: Boolean,
    ) {
        @Suppress("ReturnCount", "CyclomaticComplexMethod") // cada regra da linha é uma saída
        fun read(cells: List<String>?): Row {
            if (cells == null || cells.size != columns.width) return Row.Invalid(HEADER)
            if (cells.any { CardNumbers.looksLikeCardNumber(it) }) return Row.Invalid(CARD_NUMBER)
            if (columns.rowFilter != null && cells[columns.rowFilter].trim() !in format.rowFilterValues) {
                return Row.OutOfScope
            }
            val kind = kindOf(cells) ?: return Row.Invalid(KIND)
            val reference = cells[columns.reference].trim().let { if (kind == CARD) it.uppercase() else it }
            if (!ProviderTransaction.isReference(kind, reference)) return Row.Invalid(REFERENCE)
            if (tef && kind == CARD && reference.count { it.isDigit() } > MAX_NSU_DIGITS) return Row.Invalid(REFERENCE)
            val amount = amountOf(cells[columns.amount]) ?: return Row.Invalid(AMOUNT)
            val occurredAt = instantOf(cells[columns.occurredAt]) ?: return Row.Invalid(OCCURRED_AT)
            if (!amount.isPositive()) return Row.OutOfScope
            val ourReference = optional(cells, columns.ourReference)
            val terminal = optional(cells, columns.terminal)
            val authorization = optional(cells, columns.authorization)?.uppercase()
            val valid =
                (ourReference == null || ProviderTransaction.isOurReference(ourReference)) &&
                    (terminal == null || ProviderTransaction.isTerminal(terminal)) &&
                    (authorization == null || ProviderTransaction.isAuthorization(authorization))
            return if (valid) {
                Row.Valid(
                    ProviderTransaction(kind, reference, amount, occurredAt, ourReference, terminal, authorization),
                )
            } else {
                Row.Invalid(REFERENCE)
            }
        }

        private fun optional(
            cells: List<String>,
            index: Int?,
        ): String? = index?.let { cells[it].trim().ifEmpty { null } }

        private fun kindOf(cells: List<String>): ProviderTransactionKind? =
            format.fixedKind ?: columns.kind?.let { index ->
                ProviderTransactionKind.entries.firstOrNull { it.name == cells[index].trim().uppercase() }
            }

        private fun amountOf(text: String): Money? {
            val value = text.trim()
            val separator = Regex.escape(format.decimalSeparator)
            if (!Regex("^-?[0-9]{1,10}($separator[0-9]{1,2})?$").matches(value)) return null
            return Money.of(BigDecimal(value.replace(format.decimalSeparator, ".")))
        }

        @Suppress("TooGenericExceptionCaught")
        private fun instantOf(text: String): Instant? =
            try {
                val formatter = checkNotNull(format.timeFormatter)
                val parsed = formatter.parseBest(text.trim(), ZonedDateTime::from, LocalDateTime::from)
                when (parsed) {
                    is ZonedDateTime -> parsed.toInstant()
                    is LocalDateTime -> parsed.atZone(zone).toInstant()
                    else -> null
                }
            } catch (_: RuntimeException) {
                null
            }
    }

    private companion object {
        const val MAX_BYTES = 1 shl 20
        const val MAX_ROWS = 5_000

        /** O NSU do TEF tem no máximo 12 dígitos (D1): mais que isso é número de cartão ou lixo. */
        const val MAX_NSU_DIGITS = 12
        const val MAX_PROBLEMS = 100
        val BOM = 0xFEFF.toChar().toString()
        val LINE_BREAK = Regex("\r\n|\n|\r")
        val HEADER = StatementProblemReason.HEADER
        val KIND = StatementProblemReason.KIND
        val REFERENCE = StatementProblemReason.REFERENCE
        val AMOUNT = StatementProblemReason.AMOUNT
        val OCCURRED_AT = StatementProblemReason.OCCURRED_AT
        val CARD_NUMBER = StatementProblemReason.CARD_NUMBER
        val TOO_LARGE = StatementProblemReason.TOO_LARGE
        val CARD = ProviderTransactionKind.CARD
    }
}
