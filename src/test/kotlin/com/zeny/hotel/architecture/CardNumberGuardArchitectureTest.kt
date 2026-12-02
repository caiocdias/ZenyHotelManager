package com.zeny.hotel.architecture

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.zeny.hotel.frontdesk.web.CheckInPreAuthorizationRequest
import com.zeny.hotel.frontdesk.web.DepositSettlementRequest
import com.zeny.hotel.frontdesk.web.StayDepositRequest
import com.zeny.hotel.reservations.web.ReservationCardTokensController
import com.zeny.hotel.shared.NoCardNumber
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import jakarta.validation.Valid
import org.junit.jupiter.api.Test
import org.springframework.web.bind.annotation.RequestBody
import java.lang.reflect.AnnotatedArrayType
import java.lang.reflect.AnnotatedParameterizedType
import java.lang.reflect.AnnotatedType
import java.lang.reflect.AnnotatedWildcardType
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.Parameter
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/**
 * A guarda de número de cartão (E21 do M7, RNF-10): todo texto de um corpo de request de pagamento ou de conta é
 * recusado se parecer um PAN (`@NoCardNumber`). O teste lista os tipos alcançáveis pelos `@RequestBody` dos
 * controllers de [GUARDED_PACKAGES], dos [GUARDED_CONTROLLERS] e dos [GUARDED_FRONTDESK_TYPES] e exige a anotação em
 * cada propriedade de texto (ou coleção de texto). O M8 acrescenta `pos.web` a [GUARDED_PACKAGES].
 */
class CardNumberGuardArchitectureTest {
    private val productionClasses =
        ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("com.zeny.hotel")
            .map { it.reflect() }

    private fun bodyParameters(packagePrefix: String): List<Parameter> =
        bodyParametersOf(productionClasses.filter { it.packageName == packagePrefix })

    /** Os `@RequestBody` dos pacotes guardados e dos controllers guardados um a um (o token de cartão da reserva). */
    private fun guardedBodyParameters(): List<Parameter> =
        GUARDED_PACKAGES.flatMap { bodyParameters(it) } + bodyParametersOf(GUARDED_CONTROLLERS.map { it.java })

    private fun guardedRoots(): List<Class<*>> =
        guardedBodyParameters().flatMap { referencedClasses(it.parameterizedType) }.distinct() +
            GUARDED_FRONTDESK_TYPES

    private fun bodyParametersOf(controllers: List<Class<*>>): List<Parameter> =
        controllers
            .flatMap { controller ->
                (controller.declaredMethods.toList() + controller.methods)
                    .flatMap { it.parameters.toList() }
                    .filter { it.isAnnotationPresent(RequestBody::class.java) }
            }

    /** Os tipos do corpo, abrindo `List<X>`, arrays, curingas e variáveis de tipo (não só o tipo cru). */
    private fun bodyTypes(packagePrefix: String): Set<Class<*>> =
        bodyParameters(packagePrefix).flatMap { referencedClasses(it.parameterizedType) }.toSet()

    private fun closure(roots: Collection<Class<*>>): Set<Class<*>> {
        val seen = linkedSetOf<Class<*>>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val type = queue.removeFirst()
            if (!type.name.startsWith("com.zeny.hotel") || type.isEnum || !seen.add(type)) continue
            instanceFields(type).flatMap { referencedClasses(it.genericType) }.forEach(queue::add)
            type.permittedSubclasses?.forEach(queue::add)
        }
        return seen
    }

    private fun referencedClasses(type: Type): List<Class<*>> =
        when (type) {
            is Class<*> -> {
                if (type.isArray) referencedClasses(type.componentType) else listOf(type)
            }

            is ParameterizedType -> {
                referencedClasses(type.rawType) +
                    type.actualTypeArguments.flatMap(::referencedClasses)
            }

            is WildcardType -> {
                type.upperBounds.flatMap(::referencedClasses)
            }

            is TypeVariable<*> -> {
                type.bounds.flatMap(::referencedClasses)
            }

            is GenericArrayType -> {
                referencedClasses(type.genericComponentType)
            }

            else -> {
                emptyList()
            }
        }

    /** Os campos de instância do tipo e das superclasses do projeto (o Jackson e o validador leem a hierarquia). */
    private fun instanceFields(type: Class<*>): List<Field> =
        generateSequence(type) { it.superclass }
            .takeWhile { it.name.startsWith("com.zeny.hotel") }
            .flatMap { it.declaredFields.toList() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .toList()

    /** Texto, coleção de texto ou mapa para texto: os tipos que o validador aceita. */
    private fun isTextual(type: Type): Boolean =
        when (type) {
            is Class<*> -> {
                isText(type) || (type.isArray && isText(type.componentType))
            }

            is ParameterizedType -> {
                val raw = type.rawType as Class<*>
                val arguments = type.actualTypeArguments
                when {
                    Iterable::class.java.isAssignableFrom(raw) -> arguments.all(::isText)
                    Map::class.java.isAssignableFrom(raw) -> isText(arguments.last())
                    else -> false
                }
            }

            else -> {
                false
            }
        }

    private fun isText(type: Type) = type is Class<*> && CharSequence::class.java.isAssignableFrom(type)

    private fun textualFieldsWithoutGuard(types: Collection<Class<*>>): List<String> =
        types.flatMap { type ->
            instanceFields(type)
                .filter { isTextual(it.genericType) && !it.isAnnotationPresent(NoCardNumber::class.java) }
                .map { "${type.name}.${it.name}" }
        }

    @Test
    fun `every text property of a payment or billing request body carries @NoCardNumber`() {
        val roots = guardedRoots()
        closure(roots).shouldNotBeEmpty()

        textualFieldsWithoutGuard(closure(roots)).shouldBeEmptyListing()
    }

    @Test
    fun `the guarded packages and types still reach the request bodies this test is about`() {
        val names = closure(guardedRoots()).map { it.simpleName }

        listOf(
            "ReversalRequest",
            "ReceivePaymentRequest",
            "RegisterPreAuthorizationRequest",
            "PaymentProviderSettingsRequest",
            "PixWebhookRequest",
            "CheckInPreAuthorizationRequest",
            "CardTokenRequest",
            "StayDepositRequest",
            "StayDepositCardRequest",
            "DepositSettlementRequest",
        ).filterNot { it in names }.shouldBeEmptyListing()
    }

    @Test
    fun `a frontdesk request type outside the guarded list has no card field`() {
        val guarded = closure(GUARDED_FRONTDESK_TYPES)
        val others = closure(bodyTypes("com.zeny.hotel.frontdesk.web")) - guarded

        others
            .flatMap { type ->
                instanceFields(type).filter { it.name in CARD_FIELDS }.map { "${type.name}.${it.name}" }
            }.shouldBeEmptyListing()
    }

    @Test
    fun `@NoCardNumber appears only on text, a collection of text or a map of text`() {
        productionClasses
            .flatMap { type ->
                instanceFields(type)
                    .filter { it.isAnnotationPresent(NoCardNumber::class.java) && !isTextual(it.genericType) }
                    .map { "${type.name}.${it.name}" }
            }.shouldBeEmptyListing()
    }

    @Test
    fun `no request body type reached by the guard has a wildcard or a type variable that hides a nested type`() {
        val roots = guardedRoots()
        closure(roots)
            .flatMap { type ->
                instanceFields(type)
                    .filter { hasOpaqueTypeArgument(it.genericType) }
                    .map { "${type.name}.${it.name}: ${it.genericType}" }
            }.shouldBeEmptyListing()
    }

    @Test
    fun `no controller of a guarded package hides in a subpackage the prefix filter skips`() {
        GUARDED_PACKAGES
            .flatMap { prefix ->
                productionClasses
                    .filter { it.packageName.startsWith("$prefix.") }
                    .filter { type ->
                        (type.declaredMethods.toList() + type.methods)
                            .flatMap { it.parameters.toList() }
                            .any { it.isAnnotationPresent(RequestBody::class.java) }
                    }.map { it.name }
            }.shouldBeEmptyListing()
    }

    private fun hasOpaqueTypeArgument(type: Type): Boolean =
        when (type) {
            is WildcardType -> true
            is TypeVariable<*> -> true
            is GenericArrayType -> hasOpaqueTypeArgument(type.genericComponentType)
            is ParameterizedType -> type.actualTypeArguments.any(::hasOpaqueTypeArgument)
            else -> false
        }

    @Test
    fun `every request body parameter of the guarded controllers carries @Valid`() {
        guardedBodyParameters()
            .filterNot { it.isAnnotationPresent(Valid::class.java) }
            .map { "${it.declaringExecutable.declaringClass.name}.${it.declaringExecutable.name}(${it.name})" }
            .shouldBeEmptyListing()
    }

    @Test
    fun `every field that leads to a guarded request type cascades validation with @Valid`() {
        val reachesGuard = { type: Class<*> ->
            closure(listOf(type)).any { t ->
                instanceFields(t).any { it.isAnnotationPresent(NoCardNumber::class.java) }
            }
        }
        val roots = guardedRoots()
        guardedBodyParameters().shouldNotBeEmpty()
        GUARDED_PACKAGES.flatMap { bodyParameters(it) }.shouldNotBeEmpty()
        closure(roots)
            .flatMap { type ->
                instanceFields(type).flatMap { field ->
                    leaves(field.annotatedType, field.isAnnotationPresent(Valid::class.java))
                        .filter { (leaf, valid) ->
                            !valid && leaf is Class<*> && leaf.name.startsWith("com.zeny.hotel") &&
                                !leaf.isEnum && reachesGuard(leaf)
                        }.map { "${type.name}.${field.name}: ${it.first.typeName}" }
                }
            }.shouldBeEmptyListing()
    }

    @Test
    fun `no guarded request carries an untyped container the guard cannot see through`() {
        val roots =
            guardedBodyParameters().map { it.parameterizedType } +
                GUARDED_FRONTDESK_TYPES
        val rootProblems = roots.filter(::isUntyped).map { "body: ${it.typeName}" }
        val fieldProblems =
            closure(roots.flatMap(::referencedClasses)).flatMap { type ->
                instanceFields(type)
                    .filter { isUntyped(it.genericType) }
                    .map { "${type.name}.${it.name}: ${it.genericType.typeName}" }
            }
        (rootProblems + fieldProblems).shouldBeEmptyListing()
    }

    /** `Any`, `JsonNode`, coleção ou mapa sem tipo (ou de `Any`) e variável de tipo: o texto dentro escapa. */
    private fun isUntyped(type: Type): Boolean =
        when (type) {
            is Class<*> -> {
                type == Any::class.java || type.name.endsWith(".JsonNode") ||
                    (
                        (Iterable::class.java.isAssignableFrom(type) || Map::class.java.isAssignableFrom(type)) &&
                            type.typeParameters.isNotEmpty()
                    ) ||
                    (type.isArray && isUntyped(type.componentType))
            }

            is ParameterizedType -> {
                type.actualTypeArguments.any(::isUntyped)
            }

            is WildcardType -> {
                type.upperBounds.any(::isUntyped)
            }

            is GenericArrayType -> {
                isUntyped(type.genericComponentType)
            }

            is TypeVariable<*> -> {
                true
            }

            else -> {
                false
            }
        }

    private fun leaves(
        annotated: AnnotatedType,
        inheritedValid: Boolean,
    ): List<Pair<Type, Boolean>> {
        val valid = inheritedValid || annotated.isAnnotationPresent(Valid::class.java)
        return when (annotated) {
            is AnnotatedParameterizedType -> annotated.annotatedActualTypeArguments.flatMap { leaves(it, valid) }
            is AnnotatedArrayType -> leaves(annotated.annotatedGenericComponentType, valid)
            is AnnotatedWildcardType -> annotated.annotatedUpperBounds.flatMap { leaves(it, valid) }
            else -> listOf(annotated.type to valid)
        }
    }

    /** Falha listando todos os itens (o `shouldBeEmpty` mostra só o primeiro). */
    private fun List<String>.shouldBeEmptyListing() = withClue(joinToString("\n", "\n")) { shouldBeEmpty() }

    private companion object {
        val GUARDED_PACKAGES = listOf("com.zeny.hotel.billing.web", "com.zeny.hotel.payments.web")
        val GUARDED_CONTROLLERS = listOf(ReservationCardTokensController::class)
        val GUARDED_FRONTDESK_TYPES: List<Class<*>> =
            listOf(
                CheckInPreAuthorizationRequest::class.java,
                // M7 E27: a caução integrada do check-in e do walk-in (o apelido do terminal Smart POS é texto do
                // cliente) e o corpo do acerto da caução (só o valor do late, sem texto: entra para a guarda o seguir)
                StayDepositRequest::class.java,
                DepositSettlementRequest::class.java,
            )
        val CARD_FIELDS = setOf("nsu", "authorizationCode", "cardBrand", "cardLast4")
    }
}
