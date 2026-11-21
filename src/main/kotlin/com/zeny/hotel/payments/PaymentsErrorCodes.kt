package com.zeny.hotel.payments

import com.zeny.hotel.shared.ErrorCode

/** Códigos de erro estáveis do `payments` (ARCHITECTURE §7): um código publicado não muda de nome nem de sentido. */
object PaymentsErrorCodes {
    /**
     * 400: intenção com valor não positivo ou referência do provedor fora do formato (até 40 letras, dígitos, `.`,
     * `_` ou `-`, com menos de 13 dígitos: nunca um número de cartão).
     */
    val PAYMENT_INTENT_INVALID = ErrorCode("PAYMENT_INTENT_INVALID")

    /**
     * 409: transição fora do ciclo de vida da intenção (`PENDING → SUCCEEDED | FAILED | EXPIRED`): sair de um estado
     * final, ou vencer antes da validade ou sem ela.
     */
    val PAYMENT_INTENT_INVALID_TRANSITION = ErrorCode("PAYMENT_INTENT_INVALID_TRANSITION")

    /**
     * 422: devolução acima do disponível, que é o valor confirmado da intenção menos as devoluções pedidas ou
     * confirmadas (nada, se a intenção não está confirmada).
     */
    val PAYMENT_REFUND_EXCEEDS_CONFIRMED = ErrorCode("PAYMENT_REFUND_EXCEEDS_CONFIRMED")
}
