package com.zeny.hotel.shared

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Janelas canônicas da recusa e o CVV mascarado no log (M7 E21, correção da revisão final). */
class CardNumbersWindowsTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "parcela 1 4111 1111 1111 1111", // PAN depois de um número solto
            "ref 12 34 4111-1111-1111-1111", // vários números soltos antes
            "tel 11 3782 822463 10005", // 4-6-5 (Amex) depois de um número solto
            "x 4222 2222 2222 2", // 4-4-4-1 (13 dígitos)
            "x 4111 1111 1111 1111 123 y", // 4-4-4-4-3 no meio
        ],
    )
    fun `the refusal catches a canonical window after loose numbers`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "UHs 101 102 103 104 105", // lista de UHs
            "parcelas 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16",
            "parcela 1 4111 1111 1111 1112", // janela canônica que falha no Luhn
            "quartos 1010 1020 1030 1040 1050",
        ],
    )
    fun `the refusal does not catch lists of small numbers`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe false
    }

    @Test
    fun `the mask hides the cvv group right after a masked card number`() {
        CardNumbers.mask("cartao 4111 1111 1111 1111 123 ok") shouldBe "cartao **** **** **** 1111 *** ok"
        CardNumbers.mask("3782 822463 10005 1234") shouldBe "**** ****** *0005 ****"
        CardNumbers.mask("4111-1111-1111-1111-123") shouldBe "****-****-****-1111-***"
    }

    @Test
    fun `the mask leaves a group that is not a cvv after the card number`() {
        CardNumbers.mask("4111 1111 1111 1111 12") shouldBe "**** **** **** 1111 12"
        CardNumbers.mask("4111 1111 1111 1111 12345") shouldBe "**** **** **** 1111 12345"
    }
}
