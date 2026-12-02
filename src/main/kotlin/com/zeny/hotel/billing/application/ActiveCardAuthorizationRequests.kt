package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.CardAuthorizationView
import com.zeny.hotel.payments.CardMode
import com.zeny.hotel.payments.PaymentsApi
import org.springframework.stereotype.Component

/**
 * Os pedidos de caução integrada de uma conta que ainda seguram valor no cartão (E04 do M7, D7b), para o encerramento:
 * **toda** pré-autorização `PENDING` (o `payments` ainda a aprova depois da janela do reporte: o reporte TEF antes do
 * job, a consulta do Smart POS sem conferir a janela), a `AUTHORIZED` e, só no Smart POS, a vencida pela validade (lida
 * `EXPIRED`, com `validUntil`) sem liberação pedida: a order ainda reserva o valor até ser liberada (E26 D6). No TEF, a
 * vencida não bloqueia (regra do M3: o emissor já liberou). Liberada, capturada ou recusada, não segura nada.
 */
@Component
class ActiveCardAuthorizationRequests(
    private val requests: CardAuthorizationRequestStore,
    private val payments: PaymentsApi,
) {
    fun of(folioId: FolioId): List<CardAuthorizationRequestId> =
        requests
            .allOf(folioId)
            .filter {
                val id = CardAuthorizationId(it.cardAuthorizationId)
                val read =
                    checkNotNull(payments.cardAuthorization(id)) { "Pré-autorização ${it.cardAuthorizationId} ausente" }
                read.status == CardAuthorizationStatus.PENDING || holdsValue(read)
            }.map { it.id }

    /**
     * Se a pré-autorização [read] ainda segura valor no cartão, fora a `PENDING` (também lida pelo acerto da caução, M7
     * E27): a `AUTHORIZED` e, só no Smart POS, a vencida sem liberação pedida.
     */
    fun holdsValue(read: CardAuthorizationView): Boolean =
        when (read.status) {
            CardAuthorizationStatus.AUTHORIZED -> true
            CardAuthorizationStatus.EXPIRED -> read.holdsTerminalOrder(read.id)
            else -> false
        }

    /** A vencida do Smart POS (com `validUntil`) sem liberação pedida ainda reserva o valor na order. */
    private fun CardAuthorizationView.holdsTerminalOrder(id: CardAuthorizationId): Boolean =
        mode == CardMode.SMART_POS &&
            validUntil != null &&
            payments.cardAuthorizationTerminal(id)?.releaseStatus == null
}
