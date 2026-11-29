package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentIntentStatus
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentPurpose
import com.zeny.hotel.payments.PaymentTarget
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.FieldViolation
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UserId
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.util.UUID

/**
 * Intenção de pagamento (SPEC §8.2.8, H1 do M3; ciclo de vida no D1 da E01 do M7): a finalidade e o destino opacos, o
 * valor, o provedor e, opcional, a validade escolhida por quem a cria ([expiresAt]). Nasce pendente e o provedor a
 * confirma ([markSucceeded]) ou recusa ([markFailed]); passada a validade sem pagamento, ela vence ([expire]). Só a
 * pendente muda: fora disso, [PaymentIntentTransitionException] (e o banco recusa). Nunca é apagada. Não guarda dado de
 * cartão: só a referência curta do provedor e, no Pix, o `endToEndId` da confirmação.
 */
@Entity
@Table(name = "payment_intent", schema = "payments")
@Suppress("LongParameterList") // os dados fixos da intenção
class PaymentIntent private constructor(
    @Id
    val id: PaymentIntentId,
    @Column(name = "purpose", nullable = false, updatable = false)
    private val purposeValue: String,
    @Column(name = "target_type", nullable = false, updatable = false)
    private val targetType: String,
    @Column(name = "target_id", nullable = false, updatable = false)
    private val targetId: UUID,
    @Column(nullable = false, updatable = false)
    val amount: Money,
    @Column(name = "provider", nullable = false, updatable = false)
    private val providerValue: String,
    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Instant,
    @Column(name = "created_by", updatable = false)
    private val createdByValue: UUID?,
    @Column(name = "expires_at", updatable = false)
    val expiresAt: Instant?,
    @Column(name = "card_authorization_id", updatable = false)
    private val cardAuthorizationValue: UUID?,
) {
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: PaymentIntentStatus = PaymentIntentStatus.PENDING
        protected set

    @Column(name = "provider_reference")
    var providerReference: String? = null
        protected set

    @Column(name = "end_to_end_id")
    var endToEndId: String? = null
        protected set

    @Column(name = "succeeded_at")
    var succeededAt: Instant? = null
        protected set

    @Column(name = "failed_at")
    var failedAt: Instant? = null
        protected set

    /** O código estável da falha (coluna `failure_reason`; linhas anteriores ao M7 podem trazer texto). */
    @Column(name = "failure_reason")
    var failureCode: String? = null
        protected set

    @Column(name = "expired_at")
    var expiredAt: Instant? = null
        protected set

    @Version
    var version: Long? = null
        protected set

    val purpose: PaymentPurpose get() = PaymentPurpose(purposeValue)

    val target: PaymentTarget get() = PaymentTarget(targetType, targetId)

    val provider: PaymentProviderCode get() = PaymentProviderCode(providerValue)

    val createdBy: UserId? get() = createdByValue?.let(::UserId)

    /** A pré-autorização que esta intenção captura (E19 do M7); `null` em toda intenção que não é captura. */
    val cardAuthorizationId: CardAuthorizationId? get() = cardAuthorizationValue?.let(::CardAuthorizationId)

    /**
     * O provedor confirmou, com a referência dele (no manual, a informada) e, no Pix, o [endToEndId] do pagamento (no
     * padrão do BCB; fora dele, `IllegalArgumentException`). `true` se a intenção passou a confirmada; `false` se já
     * estava (a confirmação repetida não muda nada). Recusada ou vencida: [PaymentIntentTransitionException].
     */
    fun markSucceeded(
        reference: String?,
        now: Instant,
        endToEndId: String? = null,
    ): Boolean {
        if (status == PaymentIntentStatus.SUCCEEDED) return false
        require(endToEndId == null || PaymentIdentifiers.isEndToEndId(endToEndId)) { "endToEndId fora do padrão" }
        requirePending(PaymentIntentStatus.SUCCEEDED)
        providerReference = reference(reference)
        this.endToEndId = endToEndId
        succeededAt = now
        status = PaymentIntentStatus.SUCCEEDED
        return true
    }

    /**
     * O provedor recusou, com o [code] estável da falha (nunca o texto do provedor; fora do formato,
     * `IllegalArgumentException`). `true` se a intenção passou a recusada; `false` se já estava. Confirmada ou vencida:
     * [PaymentIntentTransitionException].
     */
    fun markFailed(
        code: String,
        now: Instant,
    ): Boolean {
        require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        if (status == PaymentIntentStatus.FAILED) return false
        requirePending(PaymentIntentStatus.FAILED)
        failureCode = code
        failedAt = now
        status = PaymentIntentStatus.FAILED
        return true
    }

    /** O provedor ainda vai confirmar: guarda a referência da cobrança. Concluída: transição inválida. */
    fun markPending(reference: String?) {
        requirePending(PaymentIntentStatus.PENDING)
        providerReference = reference(reference)
    }

    /**
     * A intenção pendente venceu sem pagamento: só com [now] na validade ([expiresAt]) ou depois. `true` se passou a
     * vencida; `false` se já estava. Sem validade, antes dela, confirmada ou recusada:
     * [PaymentIntentTransitionException]. Quem a dispara consulta o provedor antes (E02).
     */
    fun expire(now: Instant): Boolean {
        if (status == PaymentIntentStatus.EXPIRED) return false
        requirePending(PaymentIntentStatus.EXPIRED)
        val deadline = expiresAt ?: throw PaymentIntentTransitionException(status, PaymentIntentStatus.EXPIRED)
        if (now < deadline) throw PaymentIntentTransitionException(status, PaymentIntentStatus.EXPIRED)
        expiredAt = now
        status = PaymentIntentStatus.EXPIRED
        return true
    }

    private fun requirePending(target: PaymentIntentStatus) {
        if (status != PaymentIntentStatus.PENDING) throw PaymentIntentTransitionException(status, target)
    }

    override fun toString(): String = "PaymentIntent(id=$id, status=$status)"

    companion object {
        const val MAX_REFERENCE_LENGTH = 40

        /** Menos dígitos que o menor número de cartão (13): uma referência nunca carrega um cartão (RNF-10). */
        const val MAX_REFERENCE_DIGITS = 12

        private val REFERENCE = Regex("^[A-Za-z0-9._-]{1,$MAX_REFERENCE_LENGTH}$")

        /**
         * Uma intenção nova, pendente, com o valor positivo e, opcional, a validade [expiresAt], que vem de quem cria a
         * intenção: depois de [now] e nunca no `MANUAL` (que confirma na hora). [cardAuthorizationId] liga a intenção
         * à pré-autorização que ela captura (E19 do M7).
         */
        @Suppress("LongParameterList") // os dados da intenção
        fun start(
            purpose: PaymentPurpose,
            target: PaymentTarget,
            amount: Money,
            provider: PaymentProviderCode,
            createdBy: UserId?,
            now: Instant,
            expiresAt: Instant? = null,
            cardAuthorizationId: CardAuthorizationId? = null,
        ): PaymentIntent {
            if (!amount.isPositive()) throw invalid("amount", "O valor da intenção de pagamento precisa ser positivo.")
            validityProblem(provider, now, expiresAt)?.let { throw invalid("expiresAt", it) }
            return PaymentIntent(
                PaymentIntentId.new(),
                purpose.value,
                target.type,
                target.id,
                amount,
                provider.value,
                now,
                createdBy?.value,
                expiresAt,
                cardAuthorizationId?.value,
            )
        }

        private fun validityProblem(
            provider: PaymentProviderCode,
            now: Instant,
            expiresAt: Instant?,
        ): String? =
            when {
                expiresAt == null -> null
                provider == PaymentProviderCode.MANUAL -> "O registro manual de pagamento não tem validade."
                expiresAt <= now -> "A validade da intenção de pagamento precisa ser depois de agora."
                else -> null
            }

        /**
         * A referência do provedor normalizada (sem espaços nas pontas; vazia vira nula): até 40 letras, dígitos, `.`,
         * `_` ou `-`, com no máximo 12 dígitos (uma sequência de 13 a 19 dígitos tem cara de número de cartão).
         */
        fun reference(value: String?): String? {
            val trimmed = value?.trim()?.ifEmpty { null } ?: return null
            if (!REFERENCE.matches(trimmed) || trimmed.count(Char::isDigit) > MAX_REFERENCE_DIGITS) {
                throw invalid(
                    "reference",
                    "A referência do pagamento aceita até 40 letras, dígitos, `.`, `_` ou `-`, com no máximo 12 " +
                        "dígitos (nunca o número do cartão).",
                )
            }
            return trimmed
        }

        private fun invalid(
            field: String,
            message: String,
        ) = InvalidInputException(
            PaymentsErrorCodes.PAYMENT_INTENT_INVALID,
            message,
            listOf(FieldViolation(field, PaymentsErrorCodes.PAYMENT_INTENT_INVALID.value, message)),
        )
    }
}

/**
 * Transição fora do ciclo de vida da intenção (D1 da E01 do M7): `409 PAYMENT_INTENT_INVALID_TRANSITION`. A mensagem
 * só cita as situações, nunca a referência nem o valor.
 */
class PaymentIntentTransitionException(
    val from: PaymentIntentStatus,
    val to: PaymentIntentStatus,
) : ConflictException(
        PaymentsErrorCodes.PAYMENT_INTENT_INVALID_TRANSITION,
        "A intenção de pagamento não passa de $from para $to.",
    )
