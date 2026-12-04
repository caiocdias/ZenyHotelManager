package com.zeny.hotel.payments.infrastructure.itau

import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.infrastructure.wire.MAX_BODY_BYTES
import com.zeny.hotel.payments.infrastructure.wire.Reply
import org.springframework.boot.ssl.SslBundle
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

/**
 * O transporte do adaptador `ITAU` (E09 do M7): `java.net.http` com o certificado de cliente do SSL bundle (mTLS) e um
 * prazo absoluto por chamada, para o token e a chamada à API caberem juntos em `connect-timeout + read-timeout` (o
 * contrato de tempo das escritas, ARCHITECTURE §12.2). O prazo cobre a resposta inteira, corpo incluído, e o corpo
 * lido para em 1 MiB ([Reply.complete] falso acima disso). Nunca lança por status HTTP.
 */
internal class ItauHttp {
    private val clients = ConcurrentHashMap<ClientKey, HttpClient>()

    /** Uma requisição pronta: o método, a URL, os cabeçalhos e o corpo, se houver. Nunca vai a log. */
    class Outgoing(
        val method: String,
        val uri: URI,
        val headers: Map<String, String>,
        val body: ByteArray? = null,
    )

    /** O prazo da chamada acabou antes de ela sair: nada foi enviado. */
    class DeadlineBeforeSend : IOException("prazo esgotado antes do envio")

    /**
     * Envia [request] pelo cliente do [bundle] até [deadlineNanos] (`System.nanoTime()`). Lança [IOException] (a
     * classificar por [transportFailure]) ou outra exceção de programação; cada falha do cliente HTTP vira uma
     * [IOException] com a causa encadeada, que nunca vai a log.
     */
    @Suppress("ThrowsCount", "SwallowedException")
    fun send(
        bundle: SslBundle,
        connectTimeout: Duration,
        request: Outgoing,
        deadlineNanos: Long,
    ): Reply {
        val remaining = Duration.ofNanos(deadlineNanos - System.nanoTime())
        if (remaining.isNegative || remaining.isZero) throw DeadlineBeforeSend()
        val builder =
            HttpRequest
                .newBuilder(request.uri)
                .timeout(remaining)
                .method(
                    request.method,
                    request.body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody(),
                )
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        val future = client(bundle, connectTimeout).sendAsync(builder.build()) { CappedBody(MAX_BODY_BYTES) }
        return try {
            val response = future.get(remaining.toNanos(), TimeUnit.NANOSECONDS)
            val body = response.body()
            Reply(response.statusCode(), body.bytes, body.complete)
        } catch (e: TimeoutException) {
            future.cancel(true)
            throw HttpTimeoutException("prazo esgotado").apply { initCause(e) }
        } catch (e: ExecutionException) {
            throw (e.cause as? IOException) ?: IOException("falha no envio", e.cause)
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("envio interrompido", e)
        }
    }

    private fun client(
        bundle: SslBundle,
        connectTimeout: Duration,
    ): HttpClient {
        // Um bundle recarregado é um objeto novo: o cliente antigo sai do cache sem crescer para sempre.
        if (clients.size > MAX_CLIENTS) clients.clear()
        return clients.computeIfAbsent(ClientKey(bundle, connectTimeout)) {
            HttpClient
                .newBuilder()
                .sslContext(bundle.createSslContext())
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
        }
    }

    /** O cliente de um bundle (pela identidade dele, não pelo conteúdo) e de um prazo de conexão. */
    private class ClientKey(
        val bundle: SslBundle,
        val connectTimeout: Duration,
    ) {
        override fun equals(other: Any?): Boolean =
            other is ClientKey && other.bundle === bundle && other.connectTimeout == connectTimeout

        override fun hashCode(): Int = System.identityHashCode(bundle) * HASH_FACTOR + connectTimeout.hashCode()
    }

    /** O corpo lido até [max] bytes; acima disso, a leitura é cancelada e o corpo marcado incompleto. */
    private class CappedBody(
        private val max: Int,
    ) : HttpResponse.BodySubscriber<Body> {
        private val out = ByteArrayOutputStream()
        private val result = CompletableFuture<Body>()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<Body> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        override fun onNext(item: List<ByteBuffer>) {
            if (result.isDone) return
            for (buffer in item) {
                val chunk = ByteArray(minOf(buffer.remaining(), max + 1 - out.size()))
                buffer.get(chunk)
                out.write(chunk)
                if (out.size() > max) {
                    subscription?.cancel()
                    result.complete(Body(out.toByteArray().copyOf(max), false))
                    return
                }
            }
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            result.complete(Body(out.toByteArray(), true))
        }
    }

    private class Body(
        val bytes: ByteArray,
        val complete: Boolean,
    )

    companion object {
        private const val MAX_CLIENTS = 8
        private const val HASH_FACTOR = 31
        private const val CAUSE_DEPTH = 10

        /**
         * A falha de um envio que não completou. Nada saiu (prazo esgotado antes do envio, conexão recusada ou sem
         * resposta, host desconhecido, aperto de mão TLS recusado): `UNAVAILABLE`. Outro erro de I/O ou o prazo
         * esgotado com o pedido já enviado: numa escrita, o Itaú pode ter gravado (`UNKNOWN_OUTCOME`); numa leitura,
         * `UNAVAILABLE`. Outra exceção: `INTERNAL_ERROR`.
         */
        fun transportFailure(
            e: Exception,
            write: Boolean,
        ): ProviderFailure =
            when {
                e !is IOException -> ProviderFailure.INTERNAL_ERROR
                neverSent(e) -> ProviderFailure.UNAVAILABLE
                write -> ProviderFailure.UNKNOWN_OUTCOME
                else -> ProviderFailure.UNAVAILABLE
            }

        private fun neverSent(e: Throwable): Boolean =
            generateSequence(e) { it.cause?.takeIf { cause -> cause !== it } }.take(CAUSE_DEPTH).any {
                it is DeadlineBeforeSend ||
                    it is HttpConnectTimeoutException ||
                    it is ConnectException ||
                    it is UnknownHostException ||
                    it is SSLHandshakeException
            }
    }
}
