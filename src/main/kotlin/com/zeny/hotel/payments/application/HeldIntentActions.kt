package com.zeny.hotel.payments.application

import com.zeny.hotel.payments.PaymentIntentId
import com.zeny.hotel.payments.PaymentsErrorCodes
import com.zeny.hotel.shared.BadGatewayException
import com.zeny.hotel.shared.CursorPage
import com.zeny.hotel.shared.PageParams
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Os caminhos de resolução das intenções seguras de venda (E29 do M7), na ordem da D10: a primeira fase da
 * [HeldIntentResolutions] confere as regras e a aprovação (sem tocar o provedor), a consulta nova ao adquirente do
 * Smart POS roda **fora de transação** e a escrita relê tudo sob a trava. O Pix não consulta nada.
 *
 * A falha de transporte da consulta é `502 HELD_INTENT_CONSULTATION_FAILED`, sem nada gravado; a resposta que não se
 * entende (id com cara de número de cartão, campo fora do formato) chega à escrita como "sem consulta", que a recusa
 * com `422` sem eco do que o provedor disse (o log leva só a falha estável).
 */
@Service
class HeldIntentActions(
    private val resolutions: HeldIntentResolutions,
    private val providers: PaymentProviders,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** As intenções seguras de venda pendentes e sem resolução, por cursor. */
    fun list(page: PageParams): CursorPage<HeldIntentView> = resolutions.list(page)

    /** Confirma a intenção segura [intentId] com o item [itemId] da conciliação; consulta o adquirente no Smart POS. */
    fun confirm(
        intentId: PaymentIntentId,
        itemId: UUID,
        reason: String,
        approvalToken: String?,
    ): HeldIntentResolutionView {
        requireNoTransaction()
        val consulted = resolutions.confirmationTarget(intentId, itemId, reason, approvalToken)?.let(::consult)
        return resolutions.confirm(intentId, itemId, reason, approvalToken, consulted)
    }

    /** Encerra a intenção segura [intentId] com a execução [runId]; consulta o adquirente no Smart POS. */
    fun close(
        intentId: PaymentIntentId,
        runId: UUID,
        reason: String,
        approvalToken: String?,
    ): HeldIntentResolutionView {
        requireNoTransaction()
        val consulted = resolutions.closureTarget(intentId, runId, reason, approvalToken)?.let(::consult)
        return resolutions.close(intentId, runId, reason, approvalToken, consulted)
    }

    private fun requireNoTransaction() =
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A consulta ao adquirente não pode rodar dentro de uma transação."
        }

    /**
     * Com a order gravada, a consulta dela; sem ela, a busca pela nossa referência. `null`: não se entende. Também a
     * consulta da resolução da intenção segura já final (E40 do M7). Fora de transação.
     */
    fun consult(target: SmartPosTarget): ConsultedOrders? {
        val terminal = providers.terminals(target.provider) ?: throw consultationFailed()
        val correlation = target.requestId.toString()
        return try {
            val orders =
                target.orderId?.let { listOf(terminal.operation(it, correlation)) }
                    ?: terminal.operationsByReference(target.reference, correlation)
            ConsultedOrders(orders)
        } catch (e: PaymentProviderException) {
            if (e.failure == ProviderFailure.UNKNOWN_OUTCOME) {
                log.warn("Pagamentos: consulta da resolução da intenção segura não se entende: {}", e.failure)
                null
            } else {
                log.warn("Pagamentos: consulta da resolução da intenção segura falhou: {}", e.failure)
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
