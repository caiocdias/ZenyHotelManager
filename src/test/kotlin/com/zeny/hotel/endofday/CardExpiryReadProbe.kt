package com.zeny.hotel.endofday

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.IntegratedDepositExpiry
import org.springframework.beans.factory.config.BeanPostProcessor
import java.time.Instant

/**
 * A sonda da leitura das cauções integradas a vencer no contexto das etapas reais do fechamento: embrulha o bean
 * `BillingApi` e, armada, faz `cardAuthorizationRequestsExpiring` lançar `IllegalStateException` (a falha de leitura da
 * etapa `card-pre-authorizations`, que vem depois da leitura das manuais). Inerte desarmada.
 */
class CardExpiryReadProbe : BeanPostProcessor {
    @Volatile
    private var failing = false

    /** A próxima leitura das integradas lança até o [disarm]. */
    fun arm() {
        failing = true
    }

    /** Desarma. */
    fun disarm() {
        failing = false
    }

    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any = if (bean is BillingApi) ExpiryProbedBillingApi(bean, this) else bean

    internal fun beforeRead() = check(!failing) { "Falha forçada pelo teste" }
}

private class ExpiryProbedBillingApi(
    private val target: BillingApi,
    private val probe: CardExpiryReadProbe,
) : BillingApi by target {
    override fun cardAuthorizationRequestsExpiring(
        from: Instant,
        to: Instant,
    ): List<IntegratedDepositExpiry> {
        probe.beforeRead()
        return target.cardAuthorizationRequestsExpiring(from, to)
    }
}
