package com.zeny.hotel.payments.domain

import java.security.SecureRandom

/**
 * Os identificadores do `payments` com os provedores (Global Constraints da E01 do M7, RNF-10):
 * - o que o servidor gera para o provedor (o `txid` de uma cobrança, o id de uma devolução): só letras minúsculas,
 *   `[a-z]{32}`, o que cabe na regra da referência do provedor (sem dígito nenhum, nunca parece um cartão) e no padrão
 *   `[a-zA-Z0-9]{26,35}` do `txid` do BCB;
 * - o `endToEndId` do Pix, a prova do pagamento: `E` + ISPB (8 dígitos) + data e hora (12 dígitos) + 11 letras ou
 *   dígitos, conferido sempre por inteiro;
 * - o motivo de uma falha persistida: só **código estável** (`PROVIDER_REJECTED`, `EXPIRED_AT_PROVIDER`), nunca o texto
 *   do provedor.
 */
object PaymentIdentifiers {
    const val SERVER_REFERENCE_LENGTH = 32
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz"

    private val random = SecureRandom()
    private val END_TO_END_ID = Regex("^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$")
    private val FAILURE_CODE = Regex("^[A-Z][A-Z0-9_]{0,39}$")

    /** Uma referência nova, gerada pelo servidor: 32 letras minúsculas sorteadas (cerca de 150 bits). */
    fun newServerReference(): String =
        buildString(SERVER_REFERENCE_LENGTH) {
            repeat(SERVER_REFERENCE_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }

    /** `true` se [value] é um `endToEndId` do Pix no padrão estrito do BCB. */
    fun isEndToEndId(value: String): Boolean = END_TO_END_ID.matches(value)

    /** `true` se [value] é um código estável de falha: maiúscula, depois maiúsculas, dígitos ou `_`, até 40. */
    fun isFailureCode(value: String): Boolean = FAILURE_CODE.matches(value)
}
