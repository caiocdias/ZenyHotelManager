package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentProviderCode
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * O que o webhook do terminal faz com as pré-autorizações Smart POS (D10 da E23 do M7): [markRequested] marca, na
 * transação de quem chama, a verificação das pré-autorizações cujo pedido de início gravou a order do aviso, e [check]
 * a executa depois do commit, fora de transação. É só a porta do [TerminalWebhooks] para as duas peças da
 * pré-autorização ([TerminalAuthorizationStore] e [TerminalAuthorizationChecks]).
 */
@Component
class TerminalAuthorizationNotices(
    private val terminals: TerminalAuthorizationStore,
    private val checks: TerminalAuthorizationChecks,
) {
    /** Marca as pré-autorizações do [provider] com a order [orderId] para a verificação já; devolve as marcadas. */
    fun markRequested(
        provider: PaymentProviderCode,
        orderId: String,
        now: Instant,
    ): List<CardAuthorizationId> = terminals.markRequested(provider, orderId, now)

    /** Verifica a pré-autorização [authorizationId] pela consulta ao provedor. */
    fun check(authorizationId: CardAuthorizationId): TerminalCheckOutcome = checks.check(authorizationId)
}
