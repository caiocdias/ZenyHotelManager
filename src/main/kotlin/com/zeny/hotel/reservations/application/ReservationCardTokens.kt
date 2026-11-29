package com.zeny.hotel.reservations.application

import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenOwnerType
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.NewCardToken
import com.zeny.hotel.payments.PaymentsApi
import com.zeny.hotel.reservations.ReservationId
import com.zeny.hotel.reservations.ReservationStatus
import com.zeny.hotel.reservations.ReservationSummary
import com.zeny.hotel.reservations.ReservationsErrorCodes
import com.zeny.hotel.reservations.ReservationsPermissions
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.ConflictException
import com.zeny.hotel.shared.NotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Os dados do token de cartão que o cliente manda para a reserva (RNF-10: nunca o número do cartão nem o CVV). */
@Suppress("LongParameterList") // os dados do token
class CardTokenCommand(
    val token: String,
    val brand: String,
    val last4: String,
    val holderName: String,
    val expiryMonth: Int,
    val expiryYear: Int,
) {
    /** Sem o token nem o titular. */
    override fun toString(): String = "CardTokenCommand(brand=$brand, last4=$last4)"
}

/**
 * O token de cartão para garantia pela reserva (D4 da E20 do M7, H16): listar exige `reservations.reservations.read`;
 * registrar e remover, `reservations.reservations.manage`. Guarda e remove pela `PaymentsApi` com o dono `RESERVATION`
 * + id da reserva. O registro **trava a reserva** ([BookingStore.reservationForUpdate], a trava do cancelamento e do
 * no-show, e a do ouvinte [ReservationCardTokenRetention]: reserva e depois tokens, sem ciclo) antes de qualquer
 * escrita do token e confere a situação: com a trava, o fim simultâneo da reserva ou espera o registro (e o ouvinte do
 * evento dele dá o prazo ao token novo) ou o registro vê a reserva encerrada e é recusado. A listagem e a remoção
 * valem em qualquer situação. A trilha (`reservations.card-token.register` e `.remove`) não leva o token nem o
 * titular.
 */
@Service
class ReservationCardTokens(
    private val bookings: BookingStore,
    private val payments: PaymentsApi,
    private val authorization: Authorization,
    private val audit: AuditContext,
) {
    @Transactional(readOnly = true)
    fun list(reservationId: ReservationId): List<CardTokenView> {
        authorization.require(ReservationsPermissions.RESERVATIONS_READ)
        bookings.reservation(reservationId) ?: throw reservationNotFound()
        return payments.cardTokens(owner(reservationId))
    }

    @Audited(ReservationsAudit.REGISTER_CARD_TOKEN)
    @Transactional
    fun register(
        reservationId: ReservationId,
        command: CardTokenCommand,
    ): CardTokenView {
        authorization.require(ReservationsPermissions.RESERVATIONS_MANAGE)
        val owner = owner(reservationId)
        val token =
            NewCardToken(
                owner,
                command.token,
                command.brand,
                command.last4,
                command.holderName,
                command.expiryMonth,
                command.expiryYear,
            )
        val reservation = locked(reservationId)
        if (!reservation.status.active) throw ReservationCardTokenNotAllowedException(reservation.status)
        val saved = payments.registerCardToken(token)
        audit.created(ReservationsAudit.CARD_TOKEN, saved.id.value) { snapshot(reservationId, saved) }
        return saved
    }

    @Audited(ReservationsAudit.REMOVE_CARD_TOKEN)
    @Transactional
    fun remove(
        reservationId: ReservationId,
        tokenId: CardTokenId,
    ): CardTokenView {
        authorization.require(ReservationsPermissions.RESERVATIONS_MANAGE)
        locked(reservationId)
        val removed = payments.removeCardToken(owner(reservationId), tokenId)
        audit.record(
            ReservationsAudit.CARD_TOKEN,
            tokenId.value,
            mapOf("reservationId" to reservationId.toString(), "status" to "ACTIVE"),
            snapshot(reservationId, removed),
        )
        return removed
    }

    private fun owner(id: ReservationId) = CardTokenOwner(CardTokenOwnerType.RESERVATION, id.value)

    private fun locked(id: ReservationId): ReservationSummary =
        bookings.reservationForUpdate(id) ?: throw reservationNotFound()

    private fun snapshot(
        reservationId: ReservationId,
        view: CardTokenView,
    ): Map<String, Any?> =
        mapOf(
            "reservationId" to reservationId.toString(),
            "brand" to view.brand,
            "last4" to view.last4,
            "expiryMonth" to view.expiryMonth,
            "expiryYear" to view.expiryYear,
            "status" to view.status.name,
        )

    private fun reservationNotFound() =
        NotFoundException(ReservationsErrorCodes.RESERVATION_NOT_FOUND, "Reserva não encontrada.")
}

/** `409 RESERVATION_CARD_TOKEN_NOT_ALLOWED`, com a situação em `reservationStatus`. */
class ReservationCardTokenNotAllowedException(
    val status: ReservationStatus,
) : ConflictException(
        ReservationsErrorCodes.RESERVATION_CARD_TOKEN_NOT_ALLOWED,
        "A reserva encerrada, cancelada ou no-show não aceita token de cartão.",
    ) {
    override val problemProperties: Map<String, Any> get() = mapOf("reservationStatus" to status.name)
}
