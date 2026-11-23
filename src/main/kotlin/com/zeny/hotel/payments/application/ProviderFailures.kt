package com.zeny.hotel.payments.application

/**
 * Por que uma chamada a um provedor de pagamento falhou (D5 da E01 do M7, a mesma tabela da FNRH). [temporary] diz se
 * vale tentar de novo. O nome é o resultado gravado no registro de integração e devolvido pelo status: a lista pode
 * crescer.
 */
enum class ProviderFailure(
    val temporary: Boolean,
) {
    /** O provedor está desligado ou sem credencial: nenhuma chamada foi feita, e nenhuma tentativa foi gasta. */
    NOT_CONFIGURED(false),

    /** `4xx` que não os abaixo: o provedor recusou o pedido. */
    VALIDATION(false),
    UNAUTHORIZED(false),
    FORBIDDEN(false),
    NOT_FOUND(false),

    /** `429`, `3xx` ou `5xx`. */
    SERVER_ERROR(true),

    /** Conexão recusada ou esgotada, ou leitura esgotada num `GET`: o provedor não gravou nada. */
    UNAVAILABLE(true),

    /**
     * Não se sabe o que o provedor fez: a leitura esgotou numa escrita, ou a resposta `2xx` veio ambígua ou incompleta
     * (campo ausente, dois casamentos, identificador fora do padrão). Nada é confirmado: concilie pela consulta, ou
     * repita com a mesma referência idempotente, antes de qualquer outra coisa.
     */
    UNKNOWN_OUTCOME(true),

    /** Outra exceção, antes de a requisição sair ou fora do I/O dela. */
    INTERNAL_ERROR(true),
}

/**
 * Falha de uma chamada a um provedor de pagamento. [sanitizedMessage] é a mensagem do provedor sem a credencial, sem os
 * valores enviados, sem sequências longas de dígitos e sem e-mails (o saneador do adaptador).
 * Nunca encadeia a exceção do cliente HTTP como causa, porque ela pode trazer o corpo da resposta.
 */
class PaymentProviderException(
    val failure: ProviderFailure,
    val httpStatus: Int?,
    val sanitizedMessage: String?,
) : RuntimeException(
        "Provedor de pagamento: $failure" + httpStatus?.let { " (HTTP $it)" }.orEmpty() +
            sanitizedMessage?.let { ": $it" }.orEmpty(),
    )
