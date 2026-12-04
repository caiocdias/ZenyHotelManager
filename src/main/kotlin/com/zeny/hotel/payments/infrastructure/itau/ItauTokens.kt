package com.zeny.hotel.payments.infrastructure.itau

import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.infrastructure.wire.text
import tools.jackson.databind.JsonNode
import java.net.URI
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * O cache do token OAuth2 do Itaú (E09 do M7), por ambiente, URL do token, `clientId` e hash do segredo: trocar a
 * credencial ou o ambiente pede token novo. O token é reaproveitado até faltar menos que [refreshMargin] para vencer e
 * é descartado no `401` da API. Nunca vai a log, exceção nem `toString`.
 */
internal class ItauTokens(
    private val clock: Clock,
    private val refreshMargin: Duration,
) {
    private val tokens = ConcurrentHashMap<Key, Token>()

    /** A chave do token da [connection] na [tokenUrl]; o segredo entra só como SHA-256. */
    class Key private constructor(
        private val environment: PaymentProviderEnvironment,
        private val tokenUrl: URI,
        private val clientId: String,
        private val secretHash: String,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Key &&
                other.environment == environment &&
                other.tokenUrl == tokenUrl &&
                other.clientId == clientId &&
                other.secretHash == secretHash

        override fun hashCode(): Int = listOf(environment, tokenUrl, clientId, secretHash).hashCode()

        override fun toString(): String = "ItauTokens.Key(environment=$environment)"

        companion object {
            fun of(
                connection: PaymentProviderConnection,
                tokenUrl: URI,
            ): Key =
                Key(
                    connection.environment,
                    tokenUrl,
                    connection.clientId,
                    HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(connection.clientSecret.toByteArray()),
                    ),
                )
        }
    }

    private class Token(
        val value: String,
        val expiresAt: Instant,
    ) {
        override fun toString(): String = "Token(expiresAt=$expiresAt)"
    }

    /** O token válido da [key], ou `null` se não há ou falta menos que a margem para ele vencer. */
    fun valid(key: Key): String? =
        tokens[key]?.takeIf { clock.instant().plus(refreshMargin).isBefore(it.expiresAt) }?.value

    /** Guarda o token lido da resposta; devolve `null` (e não guarda) se a resposta não é um token `Bearer` válido. */
    fun store(
        key: Key,
        response: JsonNode?,
    ): String? {
        val value = response?.text("access_token")?.takeIf { it.length <= MAX_TOKEN_CHARS && TOKEN.matches(it) }
        val bearer = response?.text("token_type")?.equals("Bearer", ignoreCase = true) == true
        val expiresIn =
            response
                ?.get("expires_in")
                ?.takeIf { it.isIntegralNumber }
                ?.longValue()
                ?.takeIf { it in 1..MAX_LIFETIME_S }
        if (value == null || !bearer || expiresIn == null) return null
        tokens[key] = Token(value, clock.instant().plusSeconds(expiresIn))
        return value
    }

    /** Descarta o token da [key] (o `401` da API): a próxima chamada pede outro. */
    fun evict(key: Key) {
        tokens.remove(key)
    }

    private companion object {
        /** Um token de acesso: caracteres de token do RFC 6750, até 8 KiB. */
        val TOKEN = Regex("^[A-Za-z0-9\\-._~+/]+=*$")
        const val MAX_TOKEN_CHARS = 8192
        const val MAX_LIFETIME_S = 86_400L
    }
}
