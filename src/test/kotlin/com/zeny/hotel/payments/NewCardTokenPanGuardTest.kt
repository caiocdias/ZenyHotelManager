package com.zeny.hotel.payments

import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.UuidV7
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * A guarda de PAN do [NewCardToken] (E20 do M7, Review Focus 1; testador da etapa), sem contexto Spring: o PAN na
 * bandeira e nos 4 últimos, os separadores da regra misturados ou repetidos no token, o PAN partido por `_` em blocos
 * que não são os canônicos, e as bordas de 12 e 13 dígitos seguidos no token.
 */
class NewCardTokenPanGuardTest {
    private val owner = CardTokenOwner(CardTokenOwnerType.RESERVATION, UuidV7.generate())

    @Test
    fun `a card number in the brand or in the last four digits is refused as a card number in that field`() {
        assertSoftly {
            listOf(
                "brand" to { build(brand = "4111 1111 1111 1111") },
                "brand" to { build(brand = "VISA 4111-1111-1111-1111") },
                "last4" to { build(last4 = "4111111111111111") },
            ).forEach { (field, attempt) ->
                withClue(field) {
                    val refused = shouldThrow<InvalidInputException> { attempt() }
                    refused.code shouldBe ErrorCodes.CARD_NUMBER_NOT_ACCEPTED
                    refused.violations.single().field shouldBe field
                    refused.message shouldNotContain "4111"
                }
            }
        }
    }

    @Test
    fun `a card number in the token with the separators of the rule mixed is refused as a card number`() {
        refusedInToken(
            "4111_1111.1111:1111",
            "4111-1111_1111.1111",
            "tok:4111.1111_1111-1111",
            "4111 1111_1111:1111",
        )
    }

    @Test
    fun `a card number in the token with a separator of the rule repeated is refused as a card number`() {
        refusedInToken(
            "4111__1111__1111__1111",
            "4111..1111..1111..1111",
            "4111::1111::1111::1111",
            "4111--1111--1111--1111",
            "4111-_1111-_1111-_1111",
            "tok_4111_.1111_.1111_.1111",
        )
    }

    @Test
    fun `a card number split by underscores in non canonical blocks is refused as a card number`() {
        refusedInToken(
            "4111111_111111111",
            "41_11111111111111",
            "411111111_1111111",
            "4111111111111_111",
        )
    }

    @Test
    fun `twelve digits in a row in the token are accepted and thirteen are refused as a card number`() {
        build(token = "123456789012").token shouldBe "123456789012"
        build(token = "tok_123456789012").token shouldBe "tok_123456789012"
        build(token = "tok_123456789012_abc").token shouldBe "tok_123456789012_abc"
        refusedInToken("1234567890123", "tok_1234567890123", "tok_1234567890123_abc", "abc1234567890123xyz")
    }

    /** Cada [tokens] é recusado como PAN no campo `token`, sem eco; a falha lista todos os que passaram. */
    private fun refusedInToken(vararg tokens: String) {
        val outcomes =
            tokens.associateWith { token ->
                runCatching { build(token = token) }.fold(
                    onSuccess = { "aceito" },
                    onFailure = { refused ->
                        val invalid = refused as? InvalidInputException
                        when {
                            invalid == null -> "exceção inesperada ${refused::class.simpleName}"
                            invalid.code != ErrorCodes.CARD_NUMBER_NOT_ACCEPTED -> "recusado como ${invalid.code}"
                            invalid.violations.single().field != "token" -> "campo ${invalid.violations.single().field}"
                            invalid.message.contains(token) -> "eco do valor na mensagem"
                            else -> REFUSED
                        }
                    },
                )
            }
        outcomes.filterValues { it != REFUSED } shouldBe emptyMap()
    }

    private fun build(
        token: String = "tok_abcdefghijklmnop",
        brand: String = "VISA",
        last4: String = "1234",
    ): NewCardToken = NewCardToken(owner, token, brand, last4, "Maria da Silva", EXPIRY_MONTH, EXPIRY_YEAR)

    private companion object {
        const val EXPIRY_MONTH = 12
        const val EXPIRY_YEAR = 2030
        const val REFUSED = "recusado como PAN"
    }
}
