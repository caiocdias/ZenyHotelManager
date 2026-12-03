package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.BadGatewayException
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.PageParams
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Os caminhos de resolução das pré-autorizações Smart POS seguras (E30 do M7), na ordem da E29: a primeira fase da
 * [HeldCardAuthorizationResolutions] confere as regras e a aprovação (sem tocar o provedor), a consulta nova à order
 * roda **fora de transação** e a escrita relê tudo sob as travas.
 *
 * A falha de transporte da consulta é `502 HELD_INTENT_CONSULTATION_FAILED`, sem nada gravado; a resposta que não se
 * entende (id com cara de número de cartão, campo fora do formato) chega à escrita como "sem consulta", que a recusa
 * com `422` sem eco do que o provedor disse (o log leva só a falha estável).
 */
@Service
class HeldCardAuthorizationActions(
    private val resolutions: HeldCardAuthorizationResolutions,
    private val providers: PaymentProviders,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** As pré-autorizações Smart POS seguras, por cursor. */
    fun list(page: PageParams): CursorPage<HeldCardAuthorizationView> = resolutions.list(page)

    /** Encerra a pré-autorização segura [authorizationId] com a execução [runId], depois da consulta à order. */
    fun close(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
    ): HeldCardAuthorizationResolutionView {
        requireNoTransaction()
        val target = resolutions.closureTarget(authorizationId, runId, reason, approvalToken)
        return resolutions.close(authorizationId, runId, reason, approvalToken, consult(target))
    }

    /** Confirma a pré-autorização segura [authorizationId] pelo que a order mostra, com a execução [runId]. */
    fun confirm(
        authorizationId: CardAuthorizationId,
        runId: UUID,
        itemId: UUID?,
        reason: String,
        approvalToken: String?,
    ): HeldCardAuthorizationResolutionView {
        requireNoTransaction()
        val target = resolutions.confirmationTarget(authorizationId, runId, itemId, reason, approvalToken)
        return resolutions.confirm(authorizationId, runId, itemId, reason, approvalToken, consult(target))
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A consulta ao adquirente não pode rodar dentro de uma transação."
        }

    /** Com a order gravada, a consulta dela; sem ela, a busca pela nossa referência. `null`: não se entende. */
    private fun consult(target: HeldCardAuthorizationTarget): ConsultedOrders? {
        val terminal = providers.terminals(target.provider) ?: throw consultationFailed()
        val correlation = target.requestId.toString()
        return try {
            val orders =
                target.orderId?.let { listOf(terminal.operation(it, correlation)) }
                    ?: terminal.operationsByReference(target.reference, correlation)
            ConsultedOrders(orders)
        } catch (e: PaymentProviderException) {
            if (e.failure == ProviderFailure.UNKNOWN_OUTCOME) {
                log.warn("Pagamentos: consulta da resolução da pré-autorização segura não se entende: {}", e.failure)
                null
            } else {
                log.warn("Pagamentos: consulta da resolução da pré-autorização segura falhou: {}", e.failure)
                throw consultationFailed()
            }
        }
    }

    private fun consultationFailed() =
        BadGatewayException(
            PaymentsErrorCodes.HELD_INTENT_CONSULTATION_FAILED,
            "A consulta ao adquirente falhou; nada foi gravado. Tente de novo com outra Idempotency-Key.",
        )
}
