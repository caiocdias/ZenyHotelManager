package com.zeny.hotel.reservations.application

import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.reservations.GuestCheckedOut
import com.zeny.hotel.reservations.ReservationCancelled
import com.zeny.hotel.reservations.ReservationId
import com.zeny.hotel.reservations.ReservationMarkedNoShow
import com.zeny.hotel.reservations.ReservationReactivated
import org.slf4j.LoggerFactory
import org.springframework.modulith.events.ApplicationModuleListener
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/**
 * A retenção do token de cartão para garantia pela finalidade (D3 e D4 da E20 do M7, H16; LGPD): ouve o fim da reserva
 * ([ReservationCancelled], [GuestCheckedOut], [ReservationMarkedNoShow]) e a reativação ([ReservationReactivated]) e
 * acerta o prazo de expurgo dos tokens dela pela `PaymentsApi`, com o dono `RESERVATION` + id.
 *
 * Assíncrono, em transação própria e sem ordem garantida (uma publicação falhada é reentregue depois, inclusive fora
 * de ordem): por isso decide pela **situação atual** da reserva, relida sob a trava da linha dela
 * ([BookingStore.reservationForUpdate], a mesma de toda transição), e não pelo evento. Encerrada (`CHECKED_OUT`,
 * `CANCELLED` ou `NO_SHOW`), agenda o expurgo com o instante do evento
 * ([PaymentsApi.scheduleCardTokenPurge], idempotente: o token que já tem prazo fica com ele); ativa, limpa o prazo
 * ([PaymentsApi.cancelCardTokenPurge]). Com a trava, uma transição que confirma depois da leitura espera este ouvinte,
 * e o evento dela decide de novo. A trilha é a da `PaymentsApi`, em nome do sistema.
 */
@Component
class ReservationCardTokenRetention(
    private val bookings: BookingStore,
    private val payments: PaymentsApi,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @ApplicationModuleListener
    fun on(event: ReservationCancelled) = refresh(event.reservationId, event.cancelledAt)

    @ApplicationModuleListener
    fun on(event: GuestCheckedOut) = refresh(event.reservationId, event.checkedOutAt)

    @ApplicationModuleListener
    fun on(event: ReservationMarkedNoShow) = refresh(event.reservationId, event.markedAt)

    @ApplicationModuleListener
    fun on(event: ReservationReactivated) = refresh(event.reservationId, event.reactivatedAt)

    private fun refresh(
        reservationId: UUID,
        at: Instant,
    ) {
        val reservation = bookings.reservationForUpdate(ReservationId(reservationId))
        if (reservation == null) {
            log.warn("Reserva {} inexistente; nada a acertar nos tokens de cartão", reservationId)
            return
        }
        val owner = CardTokenOwner(CardTokenOwnerType.RESERVATION, reservationId)
        if (reservation.status.active) {
            payments.cancelCardTokenPurge(owner)
        } else {
            payments.scheduleCardTokenPurge(owner, at)
        }
    }
}
