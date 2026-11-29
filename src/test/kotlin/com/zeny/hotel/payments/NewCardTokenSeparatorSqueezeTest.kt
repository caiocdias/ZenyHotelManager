package com.zeny.hotel.payments

import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Falha fechada da guarda de PAN do token: apagados os separadores, 13 ou mais dígitos seguidos são recusados. */
class NewCardTokenSeparatorSqueezeTest {
    private val owner = CardTokenOwner(CardTokenOwnerType.RESERVATION, UuidV7.generate())

    @Test
    fun `thirteen digits split by a separator without a Luhn check are refused as a card number`() {
        listOf("1234567_890123", "1234567-890123", "123456.7890123", "tok:1234567::890123").forEach { token ->
            val refused = shouldThrow<InvalidInputException> { build(token) }
            refused.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
            refused.violations.single().field shouldBe "token"
        }
    }

    @Test
    fun `twelve digits split by separators stay accepted`() {
        build("123456_789012").token shouldBe "123456_789012"
    }

    private fun build(token: String) = NewCardToken(owner, token, "VISA", "1234", "Maria da Silva", 12, 2030)
}
