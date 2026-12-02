package com.zeny.hotel.frontdesk.application

import com.zeny.hotel.billing.BillingApi
import com.zeny.hotel.billing.FolioId
import com.zeny.hotel.billing.NewPosting
import com.zeny.hotel.billing.PostingSource
import com.zeny.hotel.billing.PostingSummary
import com.zeny.hotel.billing.TransactionCodeId
import com.zeny.hotel.frontdesk.domain.LateCheckOutAlreadyPostedException
import com.zeny.hotel.reservations.NightCharge
import com.zeny.hotel.reservations.NightChargeKind
import com.zeny.hotel.reservations.ReservationId
import com.zeny.hotel.shared.Money
import org.springframework.stereotype.Component

/** A chave do late check-out da reserva [id] (M7 E27, D4): o late lançado no acerto não é lançado de novo. */
internal fun lateCheckOutKey(id: ReservationId): String = "frontdesk:late-check-out:${id.value}"

/**
 * Os lançamentos da saída que o acerto da caução (M7 E27) e o check-out (M5 E04) fazem do mesmo jeito, na transação de
 * quem chama: as cobranças da noite da chegada (H14) e o late check-out, cada um com a sua chave de origem.
 */
@Component
class CheckOutPostings(
    private val billing: BillingApi,
) {
    /**
     * Lança a cobrança da noite da chegada com a chave dela (H14): já lançada, a `BillingApi` devolve a existente. Na
     * saída (day use) a taxa de turismo vem nula: só a hospedagem ([NightChargeKind.ROOM]) é cobrada, então o `check`
     * do código recusa qualquer outro tipo como erro de programação.
     */
    fun arrivalNight(
        folioId: FolioId,
        charge: NightCharge,
        roomCharge: TransactionCodeId,
    ): PostingSummary =
        billing.post(
            folioId,
            charge.toNewPosting {
                // Só a hospedagem não traz o código; a taxa de turismo não se cobra na saída (day use).
                check(it == NightChargeKind.ROOM) { "Cobrança $it na saída sem código" }
                roomCharge
            },
        )

    /**
     * O late check-out [fee] (nulo = sem late) da reserva [id] na conta [folioId], com a chave [lateCheckOutKey] (D4),
     * sobre **o que resta** do lançamento da chave ([BillingApi.lateCheckOutRemaining]: o original menos os estornos e
     * os ajustes): sem lançamento, lança o [fee] (nada sem ele); resta o mesmo valor do [fee] (sem ele, zero), nada
     * novo (devolve o lançamento da chave, ou nulo sem [fee]); resta outro valor,
     * `409 LATE_CHECK_OUT_ALREADY_POSTED` com o que resta, e quem chama desfaz tudo.
     */
    fun lateCheckOut(
        id: ReservationId,
        folioId: FolioId,
        fee: Money?,
        roomCharge: TransactionCodeId,
    ): PostingSummary? {
        val key = lateCheckOutKey(id)
        val posted = billing.lateCheckOutRemaining(key)
        if (posted != null && posted != (fee ?: Money.ZERO)) throw LateCheckOutAlreadyPostedException(posted)
        return fee?.let {
            billing.post(
                folioId,
                NewPosting(
                    roomCharge,
                    it,
                    description = LATE_CHECK_OUT,
                    source = PostingSource.MANUAL,
                    sourceReference = key,
                ),
            )
        }
    }

    private companion object {
        /** A descrição do lançamento do late check-out (sem dado do hóspede). */
        const val LATE_CHECK_OUT = "Late check-out"
    }
}
