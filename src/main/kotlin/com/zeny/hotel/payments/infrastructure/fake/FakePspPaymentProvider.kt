package com.zeny.hotel.payments.infrastructure.fake

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PixChargeProvider
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRefundStatus
import com.zeny.hotel.payments.application.RefundProvider
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpMethod
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * O provedor falso `FAKE_PSP` (D9 da E01 do M7): um adaptador de verdade (um `RestClient` sobre o
 * `JdkClientHttpRequestFactory`, com `exchange` para nunca receber a exceção de status do cliente) que fala um
 * protocolo mínimo inspirado na API Pix do BCB: `PUT`/`GET /cob/{txid}` e `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, com
 * `Authorization: Bearer` montado com o `clientId` e o segredo, sem OAuth. Serve aos testes e ao gate do M7 (E12),
 * contra um WireMock; os adaptadores reais (E09, E10) seguem a mesma porta.
 *
 * **Trava:** o bean só existe com `zeny.payments.allow-fake-provider=true` (os perfis `local` e `prod` trazem `false`),
 * e ele recusa o ambiente de produção ([allowsProduction] falso). Implementa só a cobrança Pix e a devolução; o
 * terminal e as transações entram na E03 e na E05.
 *
 * Cada chamada lê a conexão vigente ([PaymentProviderConnectionSource]; sem ela, `NOT_CONFIGURED`, sem chamar nada),
 * roda fora de transação do banco, registra uma linha no [PaymentIntegrationLog] e, em falha, lança
 * [PaymentProviderException] sem causa encadeada. Resposta ambígua ou incompleta é `UNKNOWN_OUTCOME`.
 */
@Component
@ConditionalOnProperty(prefix = "zeny.payments", name = ["allow-fake-provider"], havingValue = "true")
class FakePspPaymentProvider(
    private val connections: PaymentProviderConnectionSource,
    private val integrationLog: PaymentIntegrationLog,
) : PixChargeProvider,
    RefundProvider,
    IntegratedPaymentProvider {
    override val code = CODE

    override val allowsProduction = false

    private val clients = ConcurrentHashMap<Pair<Duration, Duration>, RestClient>()

    override fun createCharge(charge: NewPixCharge): PixChargeStatus =
        call(
            operation = "createCharge",
            correlationRef = charge.correlationRef,
            method = HttpMethod.PUT,
            segments = listOf("cob", charge.txid),
            body =
                jsonBytes(
                    ChargeBody(
                        ChargeBody.Calendar(charge.expiresIn.seconds),
                        ChargeBody.Value(pixAmount(charge.amount)),
                    ),
                ),
            sentValues = listOf(charge.txid, pixAmount(charge.amount)),
            knownRemoteRef = charge.txid,
        ) { tree -> chargeOf(tree, charge.txid)?.takeIf { it.amount == charge.amount } }

    override fun charge(
        txid: String,
        correlationRef: String,
    ): PixChargeStatus =
        call(
            operation = "charge",
            correlationRef = correlationRef,
            method = HttpMethod.GET,
            segments = listOf("cob", txid),
            sentValues = listOf(txid),
            knownRemoteRef = txid,
        ) { tree -> chargeOf(tree, txid) }

    override fun refund(refund: NewProviderRefund): ProviderRefundStatus =
        call(
            operation = "refund",
            correlationRef = refund.correlationRef,
            method = HttpMethod.PUT,
            segments = listOf("pix", refund.endToEndId, "devolucao", refund.refundId),
            body = jsonBytes(RefundBody(pixAmount(refund.amount))),
            sentValues = listOf(refund.endToEndId, refund.refundId, pixAmount(refund.amount)),
            knownRemoteRef = refund.refundId,
            remoteRefOf = { it.returnId },
        ) { tree -> refundOf(tree, refund.refundId)?.takeIf { it.amount == refund.amount } }

    override fun refundStatus(
        endToEndId: String,
        refundId: String,
        correlationRef: String,
    ): ProviderRefundStatus =
        call(
            operation = "refundStatus",
            correlationRef = correlationRef,
            method = HttpMethod.GET,
            segments = listOf("pix", endToEndId, "devolucao", refundId),
            sentValues = listOf(endToEndId, refundId),
            knownRemoteRef = refundId,
            remoteRefOf = { it.returnId },
        ) { tree -> refundOf(tree, refundId) }

    /**
     * Faz uma chamada: [parse] extrai o resultado do JSON da resposta (`null`, ou uma exceção dos tipos da porta, é
     * resposta ambígua ou incompleta), e [remoteRefOf] ou [knownRemoteRef] dão a referência que vai ao registro.
     */
    @Suppress("LongParameterList", "ThrowsCount", "TooGenericExceptionCaught")
    private fun <T : Any> call(
        operation: String,
        correlationRef: String,
        method: HttpMethod,
        segments: List<String>,
        body: ByteArray? = null,
        sentValues: Collection<String>,
        knownRemoteRef: String,
        remoteRefOf: (T) -> String? = { null },
        parse: (JsonNode?) -> T?,
    ): T {
        val connection =
            connections.current(code) ?: throw PaymentProviderException(ProviderFailure.NOT_CONFIGURED, null, null)
        val recorder = CallRecorder(log, integrationLog, code, connection, operation, correlationRef)

        fun fail(
            failure: ProviderFailure,
            status: Int?,
            message: String?,
        ): Nothing {
            recorder.record(failure.name, status, knownRemoteRef, message)
            throw PaymentProviderException(failure, status, message)
        }

        // Montar a URL é antes do envio: se falhar, nada saiu.
        val uri =
            try {
                requestUri(connection.baseUrl, segments)
            } catch (e: RuntimeException) {
                log.warn(
                    "Pagamentos {} {}: montagem da requisição falhou ({})",
                    code,
                    operation,
                    e.javaClass.simpleName,
                )
                fail(ProviderFailure.INTERNAL_ERROR, null, null)
            }
        val reply =
            try {
                client(connection).sendRequest(connection, method, uri, body)
            } catch (e: RuntimeException) {
                // Só a classe: a mensagem e a causa do cliente HTTP podem trazer o corpo da resposta.
                log.warn("Pagamentos {} {}: falha no envio ({})", code, operation, e.javaClass.simpleName)
                fail(sendFailure(e, write = method != HttpMethod.GET), null, null)
            }
        val tree = readTree(reply.body)
        if (reply.status !in HTTP_OK_RANGE) {
            fail(
                failureOf(reply.status),
                reply.status,
                errorMessage(tree, sentValues + connection.clientId + connection.clientSecret),
            )
        }
        val result =
            try {
                parse(tree)
            } catch (_: RuntimeException) {
                null
            } ?: fail(ProviderFailure.UNKNOWN_OUTCOME, reply.status, null)
        recorder.record(CallRecorder.SUCCESS, reply.status, remoteRefOf(result) ?: knownRemoteRef, null)
        return result
    }

    private fun client(connection: PaymentProviderConnection): RestClient =
        clients.computeIfAbsent(connection.connectTimeout to connection.readTimeout) { (connect, read) ->
            RestClient
                .builder()
                .requestFactory(
                    JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build())
                        .apply { setReadTimeout(read) },
                ).build()
        }

    companion object {
        val CODE = PaymentProviderCode("FAKE_PSP")
        private val log: Logger = LoggerFactory.getLogger(FakePspPaymentProvider::class.java)
        private val HTTP_OK_RANGE = 200..299
    }
}
