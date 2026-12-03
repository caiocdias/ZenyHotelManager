package com.zeny.hotel.endofday.application

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * A configuração da etapa `card-pre-authorizations` do fechamento (`zeny.endofday.card-pre-authorizations`, M7 E28),
 * conferida no boot: um valor inválido impede a partida. O [warningHorizon] é quanto a janela do aviso passa do início
 * do dia seguinte ao da data que fecha (D2): com o padrão de um dia, a etapa aponta a caução que vence antes de o
 * próximo fechamento rodar; um horizonte maior avisa com mais folga (a validade varia por adquirente). Vai de zero a
 * [MAX_WARNING_HORIZON].
 */
@ConfigurationProperties("zeny.endofday.card-pre-authorizations")
data class CardPreAuthorizationsProperties(
    /** Quanto a janela avança além do início do dia seguinte ao da data que fecha. */
    val warningHorizon: Duration,
) {
    init {
        require(!warningHorizon.isNegative && warningHorizon <= MAX_WARNING_HORIZON) {
            "zeny.endofday.card-pre-authorizations.warning-horizon precisa ser de PT0S a $MAX_WARNING_HORIZON"
        }
    }

    companion object {
        /** O maior horizonte aceito: 30 dias. */
        val MAX_WARNING_HORIZON: Duration = Duration.ofDays(30)
    }
}
