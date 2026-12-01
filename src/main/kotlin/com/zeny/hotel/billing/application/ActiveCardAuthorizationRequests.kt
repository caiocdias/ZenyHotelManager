package com.zeny.hotel.billing.application

import com.zeny.hotel.billing.CardAuthorizationRequestId
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.payments.CardAuthorizationId
import com.zeny.hotel.payments.CardAuthorizationStatus
import com.zeny.hotel.payments.PaymentsApi
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * Os pedidos de caução integrada de uma conta que ainda seguram valor no cartão (E04 do M7, D7b), para o encerramento:
 * a pré-autorização `AUTHORIZED` (a vencida sai `EXPIRED` na leitura do `payments`) ou `PENDING` ainda na janela do
 * reporte. Liberada, capturada, recusada ou vencida, não segura nada.
 */
@Component
class ActiveCardAuthorizationRequests(
    private val requests: CardAuthorizationRequestStore,
    private val payments: PaymentsApi,
) {
    fun of(
        folioId: FolioId,
        now: Instant,
    ): List<CardAuthorizationRequestId> =
        requests
            .allOf(folioId)
            .filter {
                val read = payments.cardAuthorization(CardAuthorizationId(it.cardAuthorizationId))
                when (read?.status) {
                    CardAuthorizationStatus.AUTHORIZED -> true
                    CardAuthorizationStatus.PENDING -> read.reportExpiresAt.isAfter(now)
                    else -> false
                }
            }.map { it.id }
}
