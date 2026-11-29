package com.zeny.hotel.guests

import java.time.Instant

/**
 * Estadia do titular para o prazo do expurgo dos dados sensíveis da FNRH (M8 E16, Q-07). A porta é do `guests` e a
 * implementa `reservations`; sem nenhum bean, o titular não tem estadia. Com vários beans vale o mais forte:
 * [GuestStayStatus.inHouse] de qualquer um e o maior [GuestStayStatus.lastCheckOutAt].
 */
interface GuestStayHistory {
    /**
     * Para os perfis [guestIds] (um titular inteiro: o perfil e os absorvidos). [forUpdate]: travar como a
     * anonimização (o expurgo real); a simulação passa `false` e não trava nada.
     */
    fun stayStatus(
        guestIds: List<GuestId>,
        forUpdate: Boolean,
    ): GuestStayStatus
}

/** [inHouse]: há hospedagem em curso; [lastCheckOutAt]: o check-out mais recente de qualquer reserva, se houve. */
data class GuestStayStatus(
    val inHouse: Boolean,
    val lastCheckOutAt: Instant?,
)

/**
 * Retenção do expurgo por submissão da FNRH ainda não resolvida (D-E16-4). A porta é do `guests` e a implementa
 * `fnrh`; sem nenhum bean, nada retém. Com vários beans vale o mais forte ([FnrhPurgeHold.BLOCKING] sobre
 * [FnrhPurgeHold.CAPPED]).
 */
interface GuestFnrhPurgeHold {
    /** Para os perfis [guestIds] (um titular inteiro): a retenção mais forte, ou `null`. */
    fun hold(guestIds: List<GuestId>): FnrhPurgeHold?
}

/**
 * - [BLOCKING]: retém sem teto (há um envio `PENDING` na frente da fila).
 * - [CAPPED]: retém só até `zeny.guests.sensitive-data-purge.fnrh-hold-cap` depois do prazo (a cabeça `FAILED` ou
 *   `INVALID` precisa de uma pessoa, que pode nunca vir).
 */
enum class FnrhPurgeHold {
    BLOCKING,
    CAPPED,
}
