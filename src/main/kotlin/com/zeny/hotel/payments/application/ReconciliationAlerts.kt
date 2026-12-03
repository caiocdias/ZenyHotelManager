package com.zeny.hotel.payments.application

import com.zeny.hotel.notifications.NotificationRecipients
import com.zeny.hotel.notifications.NotificationsApi
import com.zeny.hotel.notifications.NotificationsTypes
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentsPermissions
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate

/**
 * Os alertas do job diário da conciliação (D10 da E05 do M7): `notifications.integration-failure` para quem tem
 * `payments.reconciliation.manage`, em transação própria e **depois** do commit da execução (o job chama quando a
 * execução já terminou). O texto leva só o provedor, a data e a contagem; nunca a referência de uma transação.
 *
 * O resultado da conciliação fica gravado independentemente do alerta: uma falha do `notifications` só vai ao log
 * (provedor e classe da exceção). Custo aceito, como o da E14: o alerta pode se perder; a divergência segue na lista.
 */
@Component
class ReconciliationAlerts(
    private val notifications: NotificationsApi,
    transactionManager: PlatformTransactionManager,
) {
    private val alertTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    /** Há [unresolved] divergências não resolvidas na conciliação de [provider] em [date]. */
    fun divergences(
        provider: PaymentProviderCode,
        date: LocalDate,
        unresolved: Int,
    ) = send(
        "Conciliação do provedor $provider em $date: $unresolved divergência(s) a tratar.",
        provider,
    )

    /** A leitura das transações de [provider] para [date] falhou: a conciliação do dia não foi feita. */
    fun readFailed(
        provider: PaymentProviderCode,
        date: LocalDate,
    ) = send("Conciliação do provedor $provider em $date: a leitura das transações falhou.", provider)

    @Suppress("TooGenericExceptionCaught") // o alerta nunca pode derrubar o job
    private fun send(
        text: String,
        provider: PaymentProviderCode,
    ) {
        try {
            alertTransaction.executeWithoutResult {
                notifications.notify(
                    NotificationsTypes.INTEGRATION_FAILURE,
                    TITLE,
                    text,
                    NotificationRecipients.withPermission(PaymentsPermissions.RECONCILIATION_MANAGE),
                )
            }
        } catch (e: Exception) {
            log.warn("Pagamentos: alerta da conciliação de {} não enviado: {}", provider, e.javaClass.name)
        }
    }

    private companion object {
        const val TITLE = "Conciliação de pagamentos"
        val log: Logger = LoggerFactory.getLogger(ReconciliationAlerts::class.java)
    }
}
