package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.BusinessRuleException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.time.Instant
import java.util.UUID

/** Situação de uma devolução: pedida ao provedor, confirmada ou recusada (as duas últimas não mudam mais). */
enum class PaymentRefundStatus {
    REQUESTED,
    SUCCEEDED,
    FAILED,
}

/**
 * Devolução de uma intenção confirmada (D3 da E01 do M7), uma linha por pedido: o valor, a referência idempotente
 * gerada pelo servidor para o provedor (`[a-z]{32}`) e a situação, `REQUESTED → SUCCEEDED | FAILED`. A intenção não
 * muda: "devolvida parcial ou total" é a soma das confirmadas. Nunca é apagada; as colunas fixas, as transições e a
 * soma das pedidas e confirmadas (nunca acima do valor confirmado da intenção) são conferidas também pelo banco.
 */
@Entity
@Table(name = "refund", schema = "payments")
class PaymentRefund private constructor(
    @Id
    val id: UUID,
    @Column(name = "intent_id", nullable = false, updatable = false)
    private val intentIdValue: UUID,
    @Column(nullable = false, updatable = false)
    val amount: Money,
    @Column(nullable = false, updatable = false)
    val reference: String,
    @Column(name = "requested_at", nullable = false, updatable = false)
    val requestedAt: Instant,
) {
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: PaymentRefundStatus = PaymentRefundStatus.REQUESTED
        protected set

    @Column(name = "succeeded_at")
    var succeededAt: Instant? = null
        protected set

    @Column(name = "failed_at")
    var failedAt: Instant? = null
        protected set

    @Column(name = "failure_code")
    var failureCode: String? = null
        protected set

    @Version
    var version: Long? = null
        protected set

    val intentId: PaymentIntentId get() = PaymentIntentId(intentIdValue)

    /**
     * O provedor confirmou a devolução. `true` se passou a confirmada; `false` se já estava. Recusada:
     * `IllegalStateException`.
     */
    fun confirm(now: Instant): Boolean {
        if (status == PaymentRefundStatus.SUCCEEDED) return false
        check(status == PaymentRefundStatus.REQUESTED) { "Devolução $id já recusada não é confirmada" }
        succeededAt = now
        status = PaymentRefundStatus.SUCCEEDED
        return true
    }

    /**
     * O provedor recusou a devolução, com o [code] estável (fora do formato, `IllegalArgumentException`). `true` se
     * passou a recusada; `false` se já estava. Confirmada: `IllegalStateException`.
     */
    fun fail(
        code: String,
        now: Instant,
    ): Boolean {
        require(PaymentIdentifiers.isFailureCode(code)) { "Código de falha fora do formato" }
        if (status == PaymentRefundStatus.FAILED) return false
        check(status == PaymentRefundStatus.REQUESTED) { "Devolução $id já confirmada não é recusada" }
        failureCode = code
        failedAt = now
        status = PaymentRefundStatus.FAILED
        return true
    }

    override fun toString(): String = "PaymentRefund(id=$id, status=$status)"

    companion object {
        /**
         * Uma devolução pedida de [amount] (positivo) da intenção [intentId], até o [available] (o confirmado menos as
         * devoluções pedidas ou confirmadas; zero se a intenção não está confirmada). Acima dele:
         * `422 PAYMENT_REFUND_EXCEEDS_CONFIRMED`.
         */
        fun request(
            intentId: PaymentIntentId,
            amount: Money,
            available: Money,
            now: Instant,
        ): PaymentRefund {
            require(amount.isPositive()) { "Valor da devolução não positivo" }
            if (amount > available) {
                throw BusinessRuleException(
                    PaymentsErrorCodes.PAYMENT_REFUND_EXCEEDS_CONFIRMED,
                    "A devolução passa do valor confirmado ainda não devolvido do pagamento.",
                )
            }
            val reference = PaymentIdentifiers.newServerReference()
            return PaymentRefund(UuidV7.generate(), intentId.value, amount, reference, now)
        }
    }
}
