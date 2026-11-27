package com.zeny.hotel.shared

/**
 * Detecção de número de cartão (PAN) em texto livre, para a recusa nos DTOs ([NoCardNumber]) e para a máscara dos logs
 * (RNF-10: PAN e CVV nunca gravados nem logados em claro; M7 E21).
 *
 * Um **candidato** é uma sequência de dígitos delimitada por não dígito, contígua ou em grupos separados por um único
 * espaço ou hífen (`4111 1111 1111 1111`). Um PAN tem de 13 a 19 dígitos e passa no Luhn.
 *
 * - [looksLikeCardNumber] (recusa): o candidato inteiro, ou um prefixo dele formado por grupos inteiros, é um PAN
 *   (pega o PAN seguido do CVV ou da validade, separados por espaço). Uma sequência contígua acima de 19 dígitos não é
 *   janelada (um `endToEndId` ou um `txid` passam). Custo aceito: o PAN seguido do CVV sem separador só é recusado se a
 *   sequência inteira de até 19 dígitos passar no Luhn (cerca de 1 em 10), porque janelar prefixos contíguos daria
 *   falso positivo em CNPJ sem máscara; e cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são
 *   cartão (CNPJ sem máscara, telefone com DDI) é recusada.
 * - [mask] (log): a mesma regra mais janelas de grupos inteiros e de 13 a 19 dígitos dentro de uma sequência contígua
 *   de 13 a 19 dígitos; deixa só os 4 últimos de cada janela que é um PAN. A janela em contíguas pega o PAN seguido do
 *   CVV em até 19 dígitos (o controle que compensa a recusa) e pode esconder dígitos de um CNPJ sem máscara; o PAN
 *   seguido da validade sem separador (20 a 23 dígitos contíguos) sai em claro, como o `endToEndId`.
 */
object CardNumbers {
    private const val MIN_DIGITS = 13
    private const val MAX_DIGITS = 19
    private const val VISIBLE_DIGITS = 4
    private const val MASK_CHAR = '*'
    private const val DECIMAL_BASE = 10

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

    /** Se o texto tem um PAN pela regra da recusa (o candidato inteiro ou um prefixo de grupos inteiros). */
    fun looksLikeCardNumber(text: String): Boolean = candidates(text).any { hasCardPrefix(text, it) }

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
            val hidden = hiddenDigits(groups.map { text.substring(it.first, it.last + 1) })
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

    /** Os índices (na sequência de dígitos do candidato) que a máscara esconde. */
    private fun hiddenDigits(groups: List<String>): Set<Int> {
        val digits = groups.joinToString("")
        val hidden = HashSet<Int>()

        fun hideIfCard(
            start: Int,
            end: Int,
        ) {
            if (end - start in MIN_DIGITS..MAX_DIGITS && isLuhnValid(digits, start, end)) {
                for (i in start until end - VISIBLE_DIGITS) hidden += i
            }
        }

        // Janelas de grupos inteiros (do primeiro ao último grupo da janela).
        var groupStart = 0
        for (first in groups.indices) {
            var end = groupStart
            for (last in first until groups.size) {
                end += groups[last].length
                if (end - groupStart > MAX_DIGITS) break
                hideIfCard(groupStart, end)
            }
            groupStart += groups[first].length
        }
        // Janelas dentro de um grupo contíguo de 13 a 19 dígitos (o PAN seguido do CVV sem separador).
        groupStart = 0
        for (group in groups) {
            if (group.length in MIN_DIGITS..MAX_DIGITS) {
                for (start in 0..group.length - MIN_DIGITS) {
                    for (end in start + MIN_DIGITS..minOf(group.length, start + MAX_DIGITS)) {
                        hideIfCard(groupStart + start, groupStart + end)
                    }
                }
            }
            groupStart += group.length
        }
        return hidden
    }

    private fun isLuhnValid(digits: String): Boolean = isLuhnValid(digits, 0, digits.length)

    private fun isLuhnValid(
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
