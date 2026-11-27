package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.shared.UserId
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/**
 * Um token de cartão para garantia como está gravado em `payments.card_token` (D1 da E20 do M7), **sem o token do
 * provedor** (ninguém o lê de volta nesta etapa; a cobrança sobre ele vem depois): o titular decifrado só no `ACTIVE`,
 * a validade, a situação, o prazo de expurgo pelo fim do dono e o fim. O `toString` não mostra o titular.
 */
@Suppress("LongParameterList") // as colunas do token
class CardToken(
    val id: CardTokenId,
    val owner: CardTokenOwner,
    val provider: PaymentProviderCode,
    val environment: PaymentProviderEnvironment,
    val brand: String,
    val last4: String,
    val holderName: String?,
    val expiryMonth: Int,
    val expiryYear: Int,
    val status: CardTokenStatus,
    val purgeAfter: Instant?,
    val createdAt: Instant,
    val createdBy: UserId?,
    val endedAt: Instant?,
    val endedBy: UserId?,
) {
    /**
     * O teto da retenção (D3 da E20 do M7): o fim da validade do cartão no fuso do hotel ([validUntil]) mais a
     * [retention]. A partir dele, o token ativo é expurgado.
     */
    fun ceiling(
        zone: ZoneId,
        retention: Duration,
    ): Instant = validUntil(expiryYear, expiryMonth, zone) + retention

    fun view(): CardTokenView =
        CardTokenView(
            id,
            owner,
            provider,
            environment,
            brand,
            last4,
            holderName,
            expiryMonth,
            expiryYear,
            status,
            purgeAfter,
            createdAt,
            endedAt,
        )

    override fun toString(): String = "CardToken(id=$id, owner=$owner, status=$status)"

    companion object {
        /**
         * O primeiro instante depois da validade do cartão: o cartão vale até o fim do mês [month] de [year] no fuso
         * [zone], então vence no início do mês seguinte.
         */
        fun validUntil(
            year: Int,
            month: Int,
            zone: ZoneId,
        ): Instant =
            YearMonth
                .of(year, month)
                .plusMonths(1)
                .atDay(1)
                .atStartOfDay(zone)
                .toInstant()

        /**
         * O mês de corte do expurgo pelo teto em [now], como `ano × 12 + mês` (a expressão do índice de
         * `payments.card_token`): o token cuja validade, na mesma conta, é **menor** que ele já passou do [ceiling]. É
         * o mês, no fuso [zone], de `now − retention`, porque `validUntil + retention ≤ now` vale se e só se o início
         * do mês seguinte ao da validade não passa de `now − retention`, isto é, se a validade é anterior ao mês desse
         * instante.
         */
        fun ceilingCutoff(
            now: Instant,
            zone: ZoneId,
            retention: Duration,
        ): Int = YearMonth.from((now - retention).atZone(zone)).let { it.year * MONTHS_PER_YEAR + it.monthValue }

        private const val MONTHS_PER_YEAR = 12
    }
}
