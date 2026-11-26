package com.zeny.hotel.shared.web

import com.zeny.hotel.shared.ErrorCodes
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.FieldViolationCodes
import org.springframework.context.MessageSourceResolvable
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.validation.FieldError
import org.springframework.validation.ObjectError
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.method.annotation.HandlerMethodValidationException
import tools.jackson.databind.DatabindException
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.exc.MismatchedInputException

/**
 * Converte os erros de validação e de leitura do Spring e do Jackson em `errors[]` com código
 * estável por campo: o nome da restrição Bean Validation em `UPPER_SNAKE_CASE` (`NOT_BLANK`,
 * `SIZE`…), `REQUIRED` para ausente ou nulo e `INVALID_FORMAT` para valor que não converte.
 * A mensagem é a da restrição (em pt-BR pelo `spring.web.locale`) ou uma genérica; nunca a
 * mensagem técnica do Spring ou do Jackson.
 */
internal object FieldViolations {
    private const val TYPE_MISMATCH = "typeMismatch"

    /** Código de restrição (nome da anotação) que o Spring dá à violação de `@NoCardNumber`. */
    private const val NO_CARD_NUMBER = "NoCardNumber"

    /**
     * Início da mensagem com que o Jackson recusa o parâmetro de criador obrigatório ausente: no Kotlin, só o de tipo
     * primitivo não anulável sem valor padrão (`Int`, `Boolean`…) chega aqui; os demais viram [InvalidNullException].
     * A exceção não tem tipo próprio, e a mensagem é o único sinal.
     */
    private const val MISSING_CREATOR_PROPERTY = "Missing required creator property"
    private val CAMEL_HUMP = Regex("([a-z0-9])([A-Z])")

    fun required(field: String) = FieldViolation(field, FieldViolationCodes.REQUIRED, "campo obrigatório")

    fun invalidFormat(field: String) =
        FieldViolation(field, FieldViolationCodes.INVALID_FORMAT, "valor em formato inválido")

    /** Erro de binding ou de restrição num objeto (`@Valid @RequestBody`, `@Valid` em parâmetros de query). */
    fun of(error: ObjectError): FieldViolation {
        val field = (error as? FieldError)?.field ?: error.objectName
        return if (error is FieldError && error.isBindingFailure) invalidFormat(field) else of(field, error)
    }

    /** Erros da validação por método (restrição direto no parâmetro do controller). */
    fun of(ex: HandlerMethodValidationException): List<FieldViolation> =
        ex.parameterValidationResults.flatMap { result ->
            val parameter = result.methodParameter
            val name =
                parameter.getParameterAnnotation(RequestParam::class.java)?.name?.ifBlank { null }
                    ?: parameter.parameterName
                    ?: "arg${parameter.parameterIndex}"
            result.resolvableErrors.map { error -> if (error is FieldError) of(error) else of(name, error) }
        }

    /**
     * O campo do corpo que o Jackson não conseguiu ler, ou `null` se o problema é o JSON em si
     * (sintaxe, tipo do documento inteiro).
     */
    fun of(ex: HttpMessageNotReadableException): FieldViolation? {
        val databind = generateSequence<Throwable>(ex) { it.cause }.filterIsInstance<DatabindException>().firstOrNull()
        val field = databind?.let(::pathOf)
        return when {
            field.isNullOrEmpty() -> null
            databind is InvalidNullException || databind.isMissingCreatorProperty() -> required(field)
            else -> invalidFormat(field)
        }
    }

    /**
     * Se o Jackson recusou um parâmetro de criador obrigatório ausente, pelo início da mensagem
     * ([MISSING_CREATOR_PROPERTY]). O texto é preso pelo teste `a room type without maxAdults, or with it null, is
     * refused with REQUIRED on the field`, do `RequiredRequestPropertiesApiTest`: uma versão do Jackson que o mude
     * deixa esse teste vermelho, em vez de voltar a responder `INVALID_FORMAT` em silêncio.
     */
    private fun DatabindException?.isMissingCreatorProperty(): Boolean =
        this is MismatchedInputException && originalMessage.orEmpty().startsWith(MISSING_CREATOR_PROPERTY)

    private fun of(
        field: String,
        error: MessageSourceResolvable,
    ): FieldViolation {
        val constraint = (error as? ObjectError)?.code ?: error.codes?.lastOrNull()
        return when (constraint) {
            null -> FieldViolation(field, FieldViolationCodes.INVALID_VALUE, error.defaultMessage ?: "valor inválido")
            TYPE_MISMATCH -> invalidFormat(field)
            NO_CARD_NUMBER -> cardNumberNotAccepted(field, error)
            else -> FieldViolation(field, upperSnake(constraint), error.defaultMessage ?: "valor inválido")
        }
    }

    /** A guarda de PAN no campo, com o código estável; a mensagem é a da restrição, sem o valor rejeitado. */
    private fun cardNumberNotAccepted(
        field: String,
        error: MessageSourceResolvable,
    ) = FieldViolation(field, ErrorCodes.CARD_NUMBER_NOT_ACCEPTED.value, error.defaultMessage ?: "valor inválido")

    /** Caminho JSON do campo a partir das referências do Jackson: `items[0].price`. */
    private fun pathOf(ex: DatabindException): String {
        val path = StringBuilder()
        ex.path.forEach { reference ->
            val property = reference.propertyName
            if (property != null) {
                if (path.isNotEmpty()) path.append('.')
                path.append(property)
            } else if (reference.index >= 0) {
                path.append('[').append(reference.index).append(']')
            }
        }
        return path.toString()
    }

    private fun upperSnake(name: String): String = name.replace(CAMEL_HUMP, "$1_$2").uppercase()
}
