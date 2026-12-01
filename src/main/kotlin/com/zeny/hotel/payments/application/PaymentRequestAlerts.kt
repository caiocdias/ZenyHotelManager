package com.zeny.hotel.payments.application

import com.zeny.hotel.notifications.NotificationRecipients
import com.zeny.hotel.notifications.NotificationsApi
import com.zeny.hotel.notifications.NotificationsTypes
import com.zeny.hotel.payments.PaymentsPermissions
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.ProviderRequestOperation
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * O alerta de um pedido ao provedor que passou a `FAILED` (D6 da E14 do M7): `notifications.integration-failure` para
 * quem tem `payments.integration.manage`, **depois do commit** do resultado e em transação própria. O texto leva só a
 * operação em português, o provedor e o código estável da falha; nunca a referência, o id remoto nem dado pessoal.
 *
 * O resultado fica gravado independentemente do alerta: uma falha do `notifications` só vai ao log (id do pedido,
 * operação e classe da exceção). Custo aceito: o alerta pode se perder; o pedido segue visível no status e na métrica.
 */
@Component
class PaymentRequestAlerts(
    private val notifications: NotificationsApi,
    transactionManager: PlatformTransactionManager,
) {
    private val alertTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    /** Registra o alerta do [request] (já `FAILED`) para depois do commit da transação corrente. */
    fun afterCommit(request: PaymentProviderRequest) {
        val id = request.id
        val operation = request.operation
        val text = "Provedor ${request.provider.value}: ${label(operation)} — falhou (${request.lastFailure})"
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() {
                    @Suppress("TooGenericExceptionCaught") // o alerta nunca pode derrubar o resultado gravado
                    try {
                        alertTransaction.executeWithoutResult { notify(text) }
                    } catch (e: Exception) {
                        log.warn(
                            "Pagamentos: alerta do pedido {} ({}) não enviado: {}",
                            id,
                            operation,
                            e.javaClass.name,
                        )
                    }
                }
            },
        )
    }

    private fun notify(text: String) {
        notifications.notify(
            NotificationsTypes.INTEGRATION_FAILURE,
            TITLE,
            text,
            NotificationRecipients.withPermission(PaymentsPermissions.INTEGRATION_MANAGE),
        )
    }

    private fun label(operation: ProviderRequestOperation): String =
        when (operation) {
            ProviderRequestOperation.CREATE_PIX_CHARGE -> "criação da cobrança Pix"
            ProviderRequestOperation.REFUND -> "devolução"
            ProviderRequestOperation.START_TERMINAL_OPERATION -> "operação no terminal"
            ProviderRequestOperation.CANCEL_TERMINAL_OPERATION -> "cancelamento da operação no terminal"
            ProviderRequestOperation.START_TERMINAL_AUTHORIZATION -> "pré-autorização no terminal"
            ProviderRequestOperation.CANCEL_TERMINAL_AUTHORIZATION -> "cancelamento da pré-autorização no terminal"
            ProviderRequestOperation.CAPTURE_TERMINAL_AUTHORIZATION -> "captura da pré-autorização no terminal"
        }

    private companion object {
        const val TITLE = "Falha no envio ao provedor de pagamento"
        val log: Logger = LoggerFactory.getLogger(PaymentRequestAlerts::class.java)
    }
}
