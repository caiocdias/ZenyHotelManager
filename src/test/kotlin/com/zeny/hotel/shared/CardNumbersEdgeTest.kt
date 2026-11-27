package com.zeny.hotel.shared

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Bordas da regra de casamento de [CardNumbers] (M7 E21): limites de 13 e 19 dígitos, separadores e vizinhança. */
class CardNumbersEdgeTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "-4111111111111111", // hífen no início
            "4111111111111111-", // hífen no fim
            "4111111111111111 ", // espaço no fim
            "abc4111111111111111xyz", // letras coladas
            "x4222222222222y", // 13 dígitos exatos no meio de letras
            "pan=6304000000000000000;", // 19 dígitos exatos
            "4111 1111 1111 1111 1111 1111", // 24 dígitos em grupos: o prefixo de 16 é um PAN
            "4222 2222 2222 2 99", // prefixo de 13 dígitos em grupos desiguais
            "4 1 1 1 1 1 1 1 1 1 1 1 1 1 1 1", // grupos de 1 dígito
            "4-1-1-1-1-1-1-1-1-1-1-1-1-1-1-1", // grupos de 1 dígito com hífen
            "4111 1111-1111 1111", // separadores mistos
        ],
    )
    fun `the refusal catches the card number at the boundaries`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe true
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "4111  1111 1111 1111", // separador duplo quebra o candidato (12 dígitos no maior grupo de grupos)
            "4111 - 1111 - 1111 - 1111", // espaço-hífen-espaço
            "4111 1111 1111 1112", // falha no Luhn
            "4222222222223", // 13 dígitos que falham no Luhn
            "411111111111111111111", // 21 contíguos
            "11222333000181", // CNPJ sem máscara (14 dígitos) que falha no Luhn
        ],
    )
    fun `the refusal does not catch what the rule excludes`(text: String) {
        CardNumbers.looksLikeCardNumber(text) shouldBe false
    }

    @Test
    fun `the mask handles the 13 and 19 digit boundaries`() {
        CardNumbers.mask("4222222222222") shouldBe "*********2222"
        CardNumbers.mask("6304000000000000000") shouldBe "***************0000"
        CardNumbers.mask("411111111111") shouldBe "411111111111"
    }

    @Test
    fun `the mask keeps letters glued to the card number and masks only the digits`() {
        CardNumbers.mask("abc4111111111111111xyz") shouldBe "abc************1111xyz"
    }

    @Test
    fun `the mask handles separators at the start and at the end`() {
        CardNumbers.mask("-4111111111111111-") shouldBe "-************1111-"
    }

    @Test
    fun `the mask is idempotent and never shows the hidden digits again`() {
        val once = CardNumbers.mask("de 4111 1111 1111 1111 para 4111-1111-1111-1111")
        CardNumbers.mask(once) shouldBe once
        CardNumbers.mask("") shouldBe ""
    }
}
