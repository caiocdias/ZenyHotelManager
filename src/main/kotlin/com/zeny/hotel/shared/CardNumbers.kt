package com.zeny.hotel.shared

/**
 * Detecção de número de cartão (PAN) em texto livre, para a recusa nos DTOs ([NoCardNumber]) e para a máscara dos logs
 * (RNF-10: PAN e CVV nunca gravados nem logados em claro; M7 E21).
 *
 * Um **candidato** é uma sequência de dígitos delimitada por não dígito, contígua ou em grupos separados por um único
 * espaço ou hífen (`4111 1111 1111 1111`). Um PAN tem de 13 a 19 dígitos e passa no Luhn.
 *
 * - [looksLikeCardNumber] (recusa): o candidato inteiro, ou um prefixo dele formado por grupos inteiros, é um PAN
 *   (pega o PAN seguido do CVV ou da validade, separados por espaço); também uma janela de grupos inteiros a partir
 *   de qualquer grupo, só nos agrupamentos canônicos de PAN (`CANONICAL_GROUPINGS`: 4-4-4-4, 4-4-4-4-1 a 3, 4-4-4-1
 *   a 3, 4-6-5 e 4-6-4), que pega o PAN depois de um número solto (`parcela 1 4111 1111 1111 1111`). Uma sequência
 *   contígua acima de 19 dígitos não é janelada (um `endToEndId` ou um `txid` passam). Custo aceito: o PAN seguido do
 *   CVV sem separador só é recusado se a sequência inteira de até 19 dígitos passar no Luhn (cerca de 1 em 10),
 *   porque janelar prefixos contíguos daria
 *   falso positivo em CNPJ sem máscara; e cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são
 *   cartão (CNPJ sem máscara, telefone com DDI) é recusada.
 * - [mask] (log): a mesma regra mais janelas de grupos inteiros e de 13 a 19 dígitos dentro de uma sequência contígua
 *   de 13 a 19 dígitos; deixa só os 4 últimos de cada janela que é um PAN. A janela em contíguas pega o PAN seguido do
 *   CVV em até 19 dígitos (o controle que compensa a recusa) e pode esconder dígitos de um CNPJ sem máscara; o PAN
 *   seguido da validade sem separador (20 a 23 dígitos contíguos) sai em claro, como o `endToEndId`. Um grupo de 3
 *   ou 4 dígitos logo depois de uma janela mascarada (o CVV) também é mascarado. Custo aceito: um PAN com dígitos
 *   colados no primeiro ou no último grupo (`14111 1111 1111 1111`) escapa da recusa e da máscara.
 */
object CardNumbers {
    private const val MIN_DIGITS = 13
    private const val MAX_DIGITS = 19
    internal const val VISIBLE_DIGITS = 4
    internal val WINDOW_DIGITS = MIN_DIGITS..MAX_DIGITS
    private const val MASK_CHAR = '*'
    private const val DECIMAL_BASE = 10

    /** Os dígitos do CVV ou da validade que seguem um PAN: o grupo logo depois de uma janela mascarada. */
    internal val CVV_LENGTHS = 3..4

    /**
     * Os agrupamentos (tamanho de cada grupo) que a recusa aceita para uma janela que não começa no primeiro grupo
     * do candidato: 4-4-4-4 (16 dígitos), 4-4-4-4-1 a 3 (17 a 19, ou o PAN com o CVV), 4-4-4-1 a 3 (13 a 15) e
     * 4-6-5 e 4-6-4 (Amex e Diners). Uma lista de UHs ou de parcelas (`101 102 103 104 105`) não tem esse formato, e o
     * falso positivo não cresce com a janela solta.
     */
    private val CANONICAL_GROUPINGS: List<IntArray> =
        buildList {
            add(intArrayOf(4, 4, 4, 4))
            for (tail in 1..3) add(intArrayOf(4, 4, 4, 4, tail))
            for (tail in 1..3) add(intArrayOf(4, 4, 4, tail))
            add(intArrayOf(4, 6, 5))
            add(intArrayOf(4, 6, 4))
        }

    /**
     * Os candidatos do texto, cada um como a lista dos intervalos (no texto) dos seus grupos de dígitos: dígitos, e
     * mais grupos separados por um único espaço ou hífen; o início não pode seguir um dígito. Um varredor à mão, não
     * uma regex com repetição de grupos: a regex estoura a pilha com centenas de milhares de grupos (entrada não
     * confiável).
     */
    private fun candidates(text: String): Sequence<List<IntRange>> =
        sequence {
            var i = 0
            while (i < text.length) {
                if (!text[i].isAsciiDigit()) {
                    i++
                    continue
                }
                val groups = ArrayList<IntRange>()
                while (true) {
                    var end = i
                    while (end < text.length && text[end].isAsciiDigit()) end++
                    groups += i until end
                    i = end
                    val joins =
                        end + 1 < text.length && (text[end] == ' ' || text[end] == '-') &&
                            text[end + 1].isAsciiDigit()
                    if (!joins) break
                    i = end + 1
                }
                yield(groups)
            }
        }

    private fun Char.isAsciiDigit() = this in '0'..'9'

    /**
     * Se o texto tem um PAN pela regra da recusa: um prefixo de grupos inteiros do candidato, ou uma janela de grupos
     * inteiros em agrupamento canônico de PAN a partir de qualquer grupo ([CANONICAL_GROUPINGS]).
     */
    fun looksLikeCardNumber(text: String): Boolean =
        candidates(text).any { hasCardPrefix(text, it) || hasCanonicalWindow(text, it) }

    /**
     * Se alguma janela de grupos inteiros, a partir de qualquer grupo, tem o agrupamento de um PAN e passa no Luhn
     * (pega o PAN depois de um número solto: `parcela 1 4111 1111 1111 1111`). Cada início olha no máximo
     * 5 grupos e [MAX_DIGITS] dígitos, então o custo é linear no número de grupos.
     */
    private fun hasCanonicalWindow(
        text: String,
        groups: List<IntRange>,
    ): Boolean =
        groups.indices.any { first ->
            CANONICAL_GROUPINGS.any { grouping ->
                val last = first + grouping.size - 1
                last < groups.size &&
                    grouping.indices.all { groups[first + it].length() == grouping[it] } &&
                    isLuhnValid(windowDigits(text, groups, first, last))
            }
        }

    private fun IntRange.length() = last - first + 1

    private fun windowDigits(
        text: String,
        groups: List<IntRange>,
        first: Int,
        last: Int,
    ): String {
        val digits = StringBuilder()
        for (i in first..last) digits.append(text, groups[i].first, groups[i].last + 1)
        return digits.toString()
    }

    /**
     * Se algum prefixo de grupos inteiros do candidato é um PAN. Para no primeiro prefixo acima de [MAX_DIGITS]
     * (nenhum maior volta a casar), então o custo é linear mesmo com centenas de milhares de grupos.
     */
    private fun hasCardPrefix(
        text: String,
        groups: List<IntRange>,
    ): Boolean {
        val prefix = StringBuilder()
        return groups
            .asSequence()
            .takeWhile { prefix.length + (it.last - it.first + 1) <= MAX_DIGITS }
            .any { group ->
                prefix.append(text, group.first, group.last + 1)
                prefix.length >= MIN_DIGITS && isLuhnValid(prefix.toString())
            }
    }

    /** O texto com os dígitos dos PANs trocados por `*`, menos os 4 últimos de cada um; separadores ficam. */
    fun mask(text: String): String {
        var result: StringBuilder? = null
        for (groups in candidates(text)) {
            val hidden = HiddenDigits(groups.map { it.length() }, digitsOf(text, groups)).find()
            if (hidden.isEmpty()) continue
            val builder = result ?: StringBuilder(text).also { result = it }
            var index = 0
            for (group in groups) {
                for (position in group) {
                    if (index in hidden) builder.setCharAt(position, MASK_CHAR)
                    index++
                }
            }
        }
        return result?.toString() ?: text
    }

    private fun digitsOf(
        text: String,
        groups: List<IntRange>,
    ): String = windowDigits(text, groups, 0, groups.size - 1)

    private fun isLuhnValid(digits: String): Boolean = isLuhnValid(digits, 0, digits.length)

    internal fun isLuhnValid(
        digits: String,
        start: Int,
        end: Int,
    ): Boolean {
        var sum = 0
        var double = false
        for (i in end - 1 downTo start) {
            var digit = digits[i] - '0'
            if (double) {
                digit *= 2
                if (digit > DECIMAL_BASE - 1) digit -= DECIMAL_BASE - 1
            }
            sum += digit
            double = !double
        }
        return sum % DECIMAL_BASE == 0
    }
}

/**
 * Os índices (na sequência de dígitos do candidato, [digits]) que a máscara esconde; [lengths] são os tamanhos dos
 * grupos. Uma janela de 13 a 19 dígitos que passa no Luhn esconde tudo menos os 4 últimos, e o grupo de 3 ou 4
 * dígitos logo depois dela (o CVV) some inteiro.
 */
private class HiddenDigits(
    private val lengths: List<Int>,
    private val digits: String,
) {
    private val hidden = HashSet<Int>()

    /** Onde um grupo termina (índice do dígito seguinte) -> o tamanho do grupo que vem logo depois. */
    private val nextGroupAfter = HashMap<Int, Int>()

    fun find(): Set<Int> {
        var offset = 0
        for (i in 0 until lengths.size - 1) {
            offset += lengths[i]
            nextGroupAfter[offset] = lengths[i + 1]
        }
        hideGroupWindows()
        hideWindowsInsideGroups()
        return hidden
    }

    private fun hideIfCard(
        start: Int,
        end: Int,
    ) {
        if (end - start !in CardNumbers.WINDOW_DIGITS || !CardNumbers.isLuhnValid(digits, start, end)) return
        for (i in start until end - CardNumbers.VISIBLE_DIGITS) hidden += i
        val following = nextGroupAfter[end]
        if (following != null && following in CardNumbers.CVV_LENGTHS) {
            for (i in end until end + following) hidden += i
        }
    }

    /** Janelas de grupos inteiros (do primeiro ao último grupo da janela). */
    private fun hideGroupWindows() {
        var groupStart = 0
        for (first in lengths.indices) {
            var end = groupStart
            for (last in first until lengths.size) {
                end += lengths[last]
                if (end - groupStart > CardNumbers.WINDOW_DIGITS.last) break
                hideIfCard(groupStart, end)
            }
            groupStart += lengths[first]
        }
    }

    /** Janelas dentro de um grupo contíguo de 13 a 19 dígitos (o PAN seguido do CVV sem separador). */
    private fun hideWindowsInsideGroups() {
        val min = CardNumbers.WINDOW_DIGITS.first
        val max = CardNumbers.WINDOW_DIGITS.last
        var groupStart = 0
        for (length in lengths) {
            if (length in CardNumbers.WINDOW_DIGITS) {
                for (start in 0..length - min) {
                    val lastEnd = minOf(length, start + max)
                    for (end in start + min..lastEnd) hideIfCard(groupStart + start, groupStart + end)
                }
            }
            groupStart += length
        }
    }
}
