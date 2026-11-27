package com.zeny.hotel.shared

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.TimeUnit

/** A detecção de número de cartão (PAN) da guarda dos DTOs e da máscara dos logs (M7 E21, D1). */
class CardNumbersTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "4222222222222", // 13 dígitos
            "378282246310005", // 15 (Amex)
            "4111111111111111", // 16 (Visa)
            "5555555555554444", // 16 (Mastercard)
            "6304000000000000000", // 19
            "4111 1111 1111 1111", // com espaços
            "4111-1111-1111-1111", // com hífens
            "3782 822463 10005", // grupos desiguais
            "motivo: 4111 1111 1111 1111 devolvido", // no meio de um texto
            "4111111111111111 123", // seguido do CVV
            "4111 1111 1111 1111 123", // seguido do CVV, em grupos
            "4111-1111-1111-1111 12/28", // seguido da validade
            "4111 1111 1111 1111 12 28", // seguido da validade em grupos
        ],
    )
    fun `a card number is detected by the refusal rule`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "4111111111111112", // 16 dígitos que falham no Luhn
            "411111111111", // 12 dígitos
            "41111111111111111111", // 20 dígitos contíguos não são janelados
            "E00038166202611261230a1b2c3d4e5f", // endToEndId do Pix
            "12.345.678/0001-95", // CNPJ com máscara
            "(11) 98765-4321", // telefone formatado
            "+55 (11) 98765-4321", // telefone com DDI
            "",
            "sem dígitos",
            "reserva ZH-2026-000123",
            "Pagamento de 150,00 em 26/11/2026",
        ],
    )
    fun `a text that is not a card number is not refused`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe false
    }

    @Test
    fun `a pan followed by a cvv without separator passes the refusal when the whole run fails the luhn`() {
        // Custo aceito (D1): só a sequência inteira de até 19 dígitos conta na recusa.
        CardNumbers.looksLikeCardNumber("4111111111111111123") shouldBe false
    }

    @Test
    fun `the mask keeps only the last four digits and keeps the separators`() {
        CardNumbers.mask("pagou 4111111111111111 ok") shouldBe "pagou ************1111 ok"
        CardNumbers.mask("4111 1111 1111 1111") shouldBe "**** **** **** 1111"
        CardNumbers.mask("4111-1111-1111-1111") shouldBe "****-****-****-1111"
        CardNumbers.mask("378282246310005") shouldBe "***********0005"
    }

    @Test
    fun `the mask catches a window inside a sequence of groups`() {
        CardNumbers.mask("ref 12 4111 1111 1111 1111") shouldBe "ref 12 **** **** **** 1111"
        CardNumbers.mask("4111 1111 1111 1111 123") shouldBe "**** **** **** 1111 123"
    }

    @Test
    fun `the mask catches a pan followed by a cvv without separator even when the run fails the luhn`() {
        val masked = CardNumbers.mask("cartao 4111111111111111123")

        masked shouldStartWith "cartao ************"
        masked shouldNotContain "41111111111"
    }

    @Test
    fun `the mask leaves a pix end to end id, a cnpj and a phone readable`() {
        val endToEnd = "E00038166202611261230a1b2c3d4e5f"
        CardNumbers.mask(endToEnd) shouldBe endToEnd
        CardNumbers.mask("12.345.678/0001-95") shouldBe "12.345.678/0001-95"
        CardNumbers.mask("(11) 98765-4321") shouldBe "(11) 98765-4321"
        CardNumbers.mask("41111111111111111111") shouldBe "41111111111111111111"
        CardNumbers.mask("sem dígitos") shouldBe "sem dígitos"
    }

    @Test
    fun `the mask masks every card number in a text`() {
        CardNumbers.mask("de 4111111111111111 para 5555 5555 5555 4444") shouldBe
            "de ************1111 para **** **** **** 4444"
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `a pathological input with a huge number of groups is checked in linear time`() {
        val text = "1 ".repeat(200_000)

        CardNumbers.looksLikeCardNumber(text) shouldBe false
        CardNumbers.mask(text).length shouldBe text.length
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `a pathological input with a huge run of digits is checked in linear time`() {
        val text = "1".repeat(2_000_000)

        CardNumbers.looksLikeCardNumber(text) shouldBe false
        CardNumbers.mask(text) shouldBe text
    }
}
