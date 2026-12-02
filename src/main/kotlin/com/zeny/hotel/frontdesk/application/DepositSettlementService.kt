package com.zeny.hotel.frontdesk.application

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.BillingPermissions
import com.zeny.hotel.billing.FolioDepositSettlement
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.FolioOwner
import com.zeny.hotel.billing.FolioOwnerType
import com.zeny.hotel.billing.NewPosting
import com.zeny.hotel.billing.PostingSource
import com.zeny.hotel.billing.PostingSummary
import com.zeny.hotel.billing.TransactionCodeId
import com.zeny.hotel.billing.TransactionCodeKey
import com.zeny.hotel.frontdesk.FrontdeskPermissions
import com.zeny.hotel.frontdesk.domain.CheckOutCharges
import com.zeny.hotel.frontdesk.domain.EarlyLateFeeRules
import com.zeny.hotel.frontdesk.domain.EarlyLateQuotes
import com.zeny.hotel.frontdesk.domain.StayRules
import com.zeny.hotel.hotel.HotelApi
import com.zeny.hotel.reservations.NightCharge
import com.zeny.hotel.reservations.NightChargeKind
import com.zeny.hotel.reservations.ReservationId
import com.zeny.hotel.shared.AuditContext
import com.zeny.hotel.shared.Audited
import com.zeny.hotel.shared.Authorization
import com.zeny.hotel.shared.CurrentActor
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** O acerto da caução pedido à recepção: o valor do late check-out cotado (nulo = sem late). */
data class DepositSettlementCommand(
    val lateCheckOutFee: Money?,
)

/**
 * O resultado do acerto: as cobranças da noite da chegada lançadas (as já lançadas pela chave vêm de novo, sem
 * duplicar), o late lançado (nulo sem late) e o acerto de cada conta da reserva, na ordem do saldo do dono.
 */
data class DepositSettlementOutcome(
    val postedCharges: List<PostingSummary>,
    val lateCheckOut: PostingSummary?,
    val folios: List<FolioDepositSettlement>,
)

/** A chave do late check-out da reserva [id] (M7 E27, D4): o late lançado no acerto não é lançado de novo. */
internal fun lateCheckOutKey(id: ReservationId): String = "frontdesk:late-check-out:${id.value}"

/**
 * O acerto da caução por cartão antes do check-out (M7 E27, D2 e D3) **numa transação só**: qualquer recusa desfaz
 * tudo (os lançamentos, as capturas e as liberações pedidas). Exige `frontdesk.stays.checkout` e
 * `billing.payments.receive` (a permissão do recurso do `billing` que a captura e a liberação usam; a `BillingApi`
 * não confere).
 *
 * **Ordem** (e das travas: reserva, só lida → turno → conta): a reserva lida sem trava (inexistente `404`; só uma
 * hospedada, `409 RESERVATION_TRANSITION_NOT_ALLOWED`); o late aceito pela política vigente
 * ([EarlyLateFeeRules.acceptedFee], os mesmos `422`/`409` do check-out); se alguma conta da reserva tem caução a
 * capturar ([BillingApi.hasCapturableDeposits]), o turno aberto de quem acerta, **travado antes de qualquer
 * lançamento** ([BillingApi.requireOpenShift], `422 CASHIER_SHIFT_REQUIRED`); as cobranças pendentes da noite da
 * chegada ([CheckOutCharges.pending], com a chave de cada noite, como o check-out: nunca duas vezes) e o late com a
 * chave [lateCheckOutKey]; e o acerto de cada conta ([BillingApi.settleFolioDeposits], que trava a conta), na ordem do
 * [BillingApi.balanceOf] (o roteamento já aplicado aos lançamentos). O `409 DEPOSIT_SETTLEMENT_IN_PROGRESS` do
 * `billing` sobe como está. O envio ao provedor é do controller, depois que a transação retorna.
 */
@Service
@Suppress("LongParameterList") // as APIs públicas que o acerto orquestra
class FrontdeskDepositSettlementService(
    private val billing: BillingApi,
    private val hotel: HotelApi,
    private val authorization: Authorization,
    private val currentActor: CurrentActor,
    private val audit: AuditContext,
    private val steps: CheckInSteps,
) {
    @Audited(FrontdeskAudit.DEPOSIT_SETTLEMENT)
    @Transactional
    fun settle(
        id: ReservationId,
        command: DepositSettlementCommand,
    ): DepositSettlementOutcome {
        authorization.require(FrontdeskPermissions.STAYS_CHECK_OUT)
        authorization.require(BillingPermissions.PAYMENTS_RECEIVE)
        val reservation = steps.reservation(id)
        StayRules.requireCheckOut(reservation)
        val businessDate = hotel.currentBusinessDate()
        val pending = CheckOutCharges.pending(reservation, businessDate)
        val lateFee =
            EarlyLateFeeRules.acceptedFee(
                EarlyLateQuotes.late(hotel.policy(), reservation.departure, hotel.timezone()),
                command.lateCheckOutFee,
            )
        val owner = FolioOwner(FolioOwnerType.RESERVATION, id.value)
        if (billing.hasCapturableDeposits(billing.foliosOf(owner).map { it.id })) {
            billing.requireOpenShift(currentActor.current().userId)
        }

        val roomCharge = billing.transactionCode(TransactionCodeKey.ROOM_CHARGE).id
        val postedCharges = pending.map { post(reservation.folioId, it, roomCharge) }
        val lateCheckOut =
            lateFee?.let {
                billing.post(
                    reservation.folioId,
                    NewPosting(
                        roomCharge,
                        it,
                        description = LATE_CHECK_OUT,
                        source = PostingSource.MANUAL,
                        sourceReference = lateCheckOutKey(id),
                    ),
                )
            }
        val folios = billing.balanceOf(owner).folios.map { billing.settleFolioDeposits(it.id) }
        audit.record(
            FrontdeskAudit.STAY,
            id.value,
            mapOf("status" to reservation.status.name),
            mapOf(
                "status" to reservation.status.name,
                "postingIds" to postedCharges.map { it.id.value },
                "latePostingId" to lateCheckOut?.id?.value,
                "captureReceiptRequestIds" to folios.flatMap { f -> f.captures.map { it.receiptRequestId.value } },
                "releasedCardAuthorizationRequestIds" to
                    folios.flatMap { f -> f.releases.map { it.cardAuthorizationRequestId.value } },
                "businessDate" to businessDate,
            ),
        )
        return DepositSettlementOutcome(postedCharges, lateCheckOut, folios)
    }

    /** Lança a cobrança da noite da chegada com a chave dela (H14), como o check-out: já lançada, volta a existente. */
    private fun post(
        folioId: FolioId,
        charge: NightCharge,
        roomCharge: TransactionCodeId,
    ): PostingSummary =
        billing.post(
            folioId,
            charge.toNewPosting {
                // Só a hospedagem não traz o código; a taxa de turismo não se cobra no day use.
                check(it == NightChargeKind.ROOM) { "Cobrança $it sem código no acerto" }
                roomCharge
            },
        )

    private companion object {
        /** A descrição do lançamento do late check-out (a mesma do check-out; sem dado do hóspede). */
        const val LATE_CHECK_OUT = "Late check-out"
    }
}
