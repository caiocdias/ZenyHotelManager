package com.zeny.hotel.fnrh.application

import com.zeny.hotel.fnrh.domain.FnrhSubmissionStatus
import com.zeny.hotel.guests.FnrhPurgeHold
import com.zeny.hotel.guests.GuestFnrhPurgeHold
import com.zeny.hotel.guests.GuestId
import com.zeny.hotel.reservations.ReservationsApi
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * A retenção do expurgo dos dados sensíveis pela fila da FNRH (M8 E16, D-E16-4; porta `GuestFnrhPurgeHold` do
 * `guests`). Por reserva em que algum dos perfis é titular ou hóspede, olha a cabeça não resolvida da fila: `PENDING`
 * retém sem teto ([FnrhPurgeHold.BLOCKING]); `FAILED` ou `INVALID` retém até o teto ([FnrhPurgeHold.CAPPED], a
 * reserva inteira, com os `PENDING` parados atrás dela). Vale a mais forte entre as reservas. Sem a integração
 * configurada nada é enviado, então nada retém (reter dobraria o prazo da Q-07).
 */
@Component
class FnrhGuestPurgeHold(
    private val reservations: ReservationsApi,
    private val submissions: FnrhSubmissionStore,
    private val connections: FnrhConnectionSource,
) : GuestFnrhPurgeHold {
    @Transactional(readOnly = true)
    override fun hold(guestIds: List<GuestId>): FnrhPurgeHold? {
        if (guestIds.isEmpty() || connections.current() == null) return null
        val reservationIds = reservations.reservationIdsOfGuests(guestIds).map { it.value }
        val heads = submissions.unresolvedHeadStatuses(reservationIds)
        return when {
            FnrhSubmissionStatus.PENDING in heads -> FnrhPurgeHold.BLOCKING
            heads.isNotEmpty() -> FnrhPurgeHold.CAPPED
            else -> null
        }
    }
}
