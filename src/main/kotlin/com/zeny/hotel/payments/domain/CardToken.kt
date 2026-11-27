package com.zeny.hotel.payments.domain

import com.zeny.hotel.payments.CardTokenId
import com.zeny.hotel.payments.CardTokenOwner
import com.zeny.hotel.payments.CardTokenStatus
import com.zeny.hotel.payments.CardTokenView
import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.shared.UserId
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
    }
}
