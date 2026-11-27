package com.zeny.hotel.shared

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/** O validador de `@NoCardNumber` (M7 E21): os tipos aceitos e a falha alta para os demais. */
class NoCardNumberValidatorTest {
    private val validator = NoCardNumberValidator()
    private val pan = "4111 1111 1111 1111"

    private fun valid(value: Any?) = validator.isValid(value, null)

    @Test
    fun `null, text, collections, arrays and maps of text are validated`() {
        valid(null) shouldBe true
        valid("livre") shouldBe true
        valid(pan) shouldBe false
        valid(listOf("a", pan)) shouldBe false
        valid(setOf("a")) shouldBe true
        valid(arrayOf("a", pan)) shouldBe false
        valid(arrayOf("a", "b")) shouldBe true
        valid(mapOf("k" to pan)) shouldBe false
        valid(mapOf("k" to "v")) shouldBe true
    }

    @Test
    fun `a type that is not text fails loudly with the type name`() {
        shouldThrow<IllegalStateException> { valid(42) }.message shouldContain "Integer"
        shouldThrow<IllegalStateException> { valid(listOf(listOf("a"))) }.message shouldContain "List"
        shouldThrow<IllegalStateException> { valid(mapOf("k" to 1)) }.message shouldContain "Integer"
        shouldThrow<IllegalStateException> { valid(arrayOf<Any>(1, 2)) }.message shouldContain "Integer"
    }
}
