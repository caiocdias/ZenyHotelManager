package com.zeny.hotel.shared

import jakarta.validation.Constraint
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.Payload
import kotlin.reflect.KClass

/**
 * Recusa, num campo de texto de request (`String?` ou coleção de `String`), o valor que parece um número de cartão
 * ([CardNumbers.looksLikeCardNumber]): o servidor não recebe nem grava PAN (RNF-10, PCI). A violação sai com o
 * código `CARD_NUMBER_NOT_ACCEPTED`, no campo e no problema (`ApiExceptionHandler`), nunca com o valor. Use
 * `@field:NoCardNumber` nas propriedades de DTO e `@NoCardNumber` direto num parâmetro validado por método.
 */
@Target(AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
@Constraint(validatedBy = [NoCardNumberValidator::class])
annotation class NoCardNumber(
    val message: String =
        "O valor parece um número de cartão, que o servidor não aceita; " +
            "se não for, separe os dígitos de outro modo.",
    val groups: Array<KClass<*>> = [],
    val payload: Array<KClass<out Payload>> = [],
)

/**
 * Valida [NoCardNumber]: nulo passa; texto, coleção, `Array` e valores de `Map` de texto passam se nenhum texto
 * parece um PAN. Qualquer outro tipo (ou elemento que não é texto, como uma coleção aninhada) falha alto com
 * [IllegalStateException], para o uso errado da anotação aparecer nos testes em vez de passar em silêncio.
 */
class NoCardNumberValidator : ConstraintValidator<NoCardNumber, Any?> {
    override fun isValid(
        value: Any?,
        context: ConstraintValidatorContext?,
    ): Boolean =
        when (value) {
            null -> true
            is Iterable<*> -> value.all(::isText)
            is Array<*> -> value.all(::isText)
            is Map<*, *> -> value.values.all(::isText)
            else -> isText(value)
        }

    private fun isText(value: Any?): Boolean =
        when (value) {
            null -> true
            is CharSequence -> !CardNumbers.looksLikeCardNumber(value.toString())
            else -> error("@NoCardNumber só vale para texto, coleção, array ou mapa de texto: ${value.javaClass.name}")
        }
}
