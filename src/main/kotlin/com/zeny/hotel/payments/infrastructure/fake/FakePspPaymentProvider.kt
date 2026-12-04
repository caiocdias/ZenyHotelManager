package com.zeny.hotel.payments.infrastructure.fake

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.application.IntegratedPaymentProvider
import com.zeny.hotel.payments.application.NewPixCharge
import com.zeny.hotel.payments.application.NewProviderRefund
import com.zeny.hotel.payments.application.NewTerminalOperation
import com.zeny.hotel.payments.application.NewTerminalRefund
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PixChargeProvider
import com.zeny.hotel.payments.application.PixChargeStatus
import com.zeny.hotel.payments.application.ProviderFailure
import com.zeny.hotel.payments.application.ProviderRefundState
import com.zeny.hotel.payments.application.ProviderRefundStatus
import com.zeny.hotel.payments.application.ProviderTransaction
import com.zeny.hotel.payments.application.RefundProvider
import com.zeny.hotel.payments.application.TerminalCancelResult
import com.zeny.hotel.payments.application.TerminalCancelResult.Accepted
import com.zeny.hotel.payments.application.TerminalCancelResult.Canceled
import com.zeny.hotel.payments.application.TerminalCaptureMode
import com.zeny.hotel.payments.application.TerminalCaptureResult
import com.zeny.hotel.payments.application.TerminalCaptureResult.Captured
import com.zeny.hotel.payments.application.TerminalOperationCancel
import com.zeny.hotel.payments.application.TerminalOperationCapture
import com.zeny.hotel.payments.application.TerminalOperationState
import com.zeny.hotel.payments.application.TerminalOperationStatus
import com.zeny.hotel.payments.application.TerminalProvider
import com.zeny.hotel.payments.application.TerminalRefund
import com.zeny.hotel.payments.application.TransactionSource
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.wire.CallRecorder
import com.zeny.hotel.payments.infrastructure.wire.ChargeBody
import com.zeny.hotel.payments.infrastructure.wire.RefundBody
import com.zeny.hotel.payments.infrastructure.wire.TransactionPage
import com.zeny.hotel.payments.infrastructure.wire.chargeOf
import com.zeny.hotel.payments.infrastructure.wire.failureOf
import com.zeny.hotel.payments.infrastructure.wire.jsonBytes
import com.zeny.hotel.payments.infrastructure.wire.pixAmount
import com.zeny.hotel.payments.infrastructure.wire.pixPageOf
import com.zeny.hotel.payments.infrastructure.wire.readTree
import com.zeny.hotel.payments.infrastructure.wire.refundOf
import com.zeny.hotel.payments.infrastructure.wire.requestUri
import com.zeny.hotel.payments.infrastructure.wire.sendFailure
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
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * O provedor falso `FAKE_PSP` (D9 da E01 do M7): um adaptador de verdade (um `RestClient` sobre o
 * `JdkClientHttpRequestFactory`, com `exchange` para nunca receber a exceção de status do cliente) que fala um
 * protocolo mínimo inspirado na API Pix do BCB: `PUT`/`GET /cob/{txid}` e `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, com
 * `Authorization: Bearer` montado com o `clientId` e o segredo, sem OAuth. Serve aos testes e ao gate do M7 (E12),
 * contra um WireMock; os adaptadores reais (E09, E10) seguem a mesma porta.
 *
 * **Trava:** o bean só existe com `zeny.payments.allow-fake-provider=true` (os perfis `local` e `prod` trazem `false`),
 * e ele recusa o ambiente de produção ([allowsProduction] falso). Implementa a cobrança Pix, a devolução e o terminal
 * (o protocolo de orders do [FakePspTerminalWire], E18) e as transações do período (E05): `GET /pix?inicio=&fim=` e
 * `GET /v1/payments/search`, páginas de [PAGE_SIZE], no máximo [MAX_PAGES] por fonte e o prazo total
 * `zeny.payments.reconciliation.read-deadline` somando as páginas.
 *
 * Cada chamada lê a conexão vigente ([PaymentProviderConnectionSource]; sem ela, `NOT_CONFIGURED`, e se a leitura
 * falha, `INTERNAL_ERROR`, sem chamar nada), roda fora de transação do banco, registra uma linha no
 * [PaymentIntegrationLog] e, em falha, lança [PaymentProviderException] sem causa encadeada e sem nenhum texto do
 * provedor (o corpo de uma resposta de erro nunca é interpretado nem registrado). Resposta ambígua, incompleta ou acima
 * de 1 MiB é `UNKNOWN_OUTCOME`.
 */
@Component
@Suppress("TooManyFunctions") // uma função por operação da porta
@ConditionalOnProperty(prefix = "zeny.payments", name = ["allow-fake-provider"], havingValue = "true")
class FakePspPaymentProvider(
    private val connections: PaymentProviderConnectionSource,
    private val integrationLog: PaymentIntegrationLog,
    private val properties: PaymentsProperties = PaymentsProperties(),
) : PixChargeProvider,
    RefundProvider,
    TerminalProvider,
    TransactionSource,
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
            knownRemoteRef = charge.txid,
        ) { _, tree -> chargeOf(tree, charge.txid)?.takeIf { it.amount == charge.amount } }

    override fun charge(
        txid: String,
        correlationRef: String,
    ): PixChargeStatus =
        call(
            operation = "charge",
            correlationRef = correlationRef,
            method = HttpMethod.GET,
            segments = listOf("cob", txid),
            knownRemoteRef = txid,
        ) { _, tree -> chargeOf(tree, txid) }

    override fun refund(refund: NewProviderRefund): ProviderRefundStatus =
        call(
            operation = "refund",
            correlationRef = refund.correlationRef,
            method = HttpMethod.PUT,
            segments = listOf("pix", refund.endToEndId, "devolucao", refund.refundId),
            body = jsonBytes(RefundBody(pixAmount(refund.amount))),
            knownRemoteRef = refund.refundId,
            remoteRefOf = { it.returnId },
        ) { _, tree -> refundOf(tree, refund.refundId)?.takeIf { it.amount == refund.amount } }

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
            knownRemoteRef = refundId,
            remoteRefOf = { it.returnId },
        ) { _, tree -> refundOf(tree, refundId) }

    override fun startOperation(op: NewTerminalOperation): TerminalOperationStatus =
        call(
            operation = "startOperation",
            correlationRef = op.correlationRef,
            method = HttpMethod.POST,
            segments = listOf("v1", "orders"),
            body = jsonBytes(OrderBody.of(op)),
            headers = mapOf("X-Idempotency-Key" to op.operationId),
            knownRemoteRef = op.operationId,
            remoteRefOf = { it.orderId },
        ) { _, tree ->
            orderOf(tree)?.takeIf {
                it.externalReference == op.operationId &&
                    it.terminalRef == op.terminalRef &&
                    it.amount == op.amount &&
                    it.capture == op.capture
            }
        }

    override fun operation(
        orderId: String,
        correlationRef: String,
    ): TerminalOperationStatus =
        call(
            operation = "operation",
            correlationRef = correlationRef,
            method = HttpMethod.GET,
            segments = listOf("v1", "orders", orderId),
            knownRemoteRef = orderId,
        ) { _, tree -> orderOf(tree)?.takeIf { it.orderId == orderId } }

    override fun operationsByReference(
        externalReference: String,
        correlationRef: String,
    ): List<TerminalOperationStatus> =
        call(
            operation = "operationsByReference",
            correlationRef = correlationRef,
            method = HttpMethod.GET,
            segments = listOf("v1", "orders"),
            query = mapOf("external_reference" to externalReference),
            knownRemoteRef = externalReference,
        ) { _, tree -> ordersOf(tree) }

    override fun cancelOperation(cancel: TerminalOperationCancel): TerminalCancelResult =
        call(
            operation = "cancelOperation",
            correlationRef = cancel.correlationRef,
            method = HttpMethod.POST,
            segments = listOf("v1", "orders", cancel.orderId, "cancel"),
            headers = mapOf("X-Idempotency-Key" to cancel.cancelId, "x-allow-cancelable-status" to "at_terminal"),
            acceptedStatuses = HTTP_OK_RANGE + HTTP_CONFLICT,
            knownRemoteRef = cancel.orderId,
        ) { status, tree ->
            when (status) {
                // A order já final: o corpo nunca é interpretado.
                HTTP_CONFLICT -> TerminalCancelResult.NotCancelable

                HTTP_ACCEPTED -> orderOf(tree)?.takeIf { it.orderId == cancel.orderId }?.let { Accepted(it) }

                else -> orderOf(tree)?.takeIf { it.orderId == cancel.orderId }?.let { Canceled(it) }
            }
        }

    override fun captureOperation(capture: TerminalOperationCapture): TerminalCaptureResult =
        call(
            operation = "captureOperation",
            correlationRef = capture.correlationRef,
            method = HttpMethod.POST,
            segments = listOf("v1", "orders", capture.orderId, "capture"),
            body = jsonBytes(CaptureBody.of(capture)),
            headers = mapOf("X-Idempotency-Key" to capture.captureId),
            acceptedStatuses = HTTP_OK_RANGE + HTTP_CONFLICT,
            knownRemoteRef = capture.orderId,
        ) { status, tree ->
            when (status) {
                // A order fora da espera da captura: o corpo nunca é interpretado.
                HTTP_CONFLICT -> TerminalCaptureResult.NotCapturable

                // Só o `200` com a order capturada que foi pedida: outra order, outro valor ou captura automática não.
                HTTP_OK -> orderOf(tree)?.takeIf { it.isCaptureOf(capture) }?.let { Captured(it) }

                else -> null
            }
        }

    override fun refundOperation(refund: NewTerminalRefund): TerminalRefund =
        call(
            operation = "refundOperation",
            correlationRef = refund.correlationRef,
            method = HttpMethod.POST,
            segments = listOf("v1", "orders", refund.orderId, "refund"),
            headers = mapOf("X-Idempotency-Key" to refund.refundId),
            acceptedStatuses = HTTP_OK_RANGE + HTTP_CONFLICT,
            knownRemoteRef = refund.orderId,
            remoteRefOf = { it.providerRefundId },
        ) { status, tree ->
            when (status) {
                // A order fora da janela ou já reembolsada: o corpo nunca é interpretado.
                HTTP_CONFLICT -> {
                    TerminalRefund(null, refund.amount, ProviderRefundState.NOT_DONE)
                }

                else -> {
                    orderOf(
                        tree,
                    )?.takeIf { it.orderId == refund.orderId }?.refund?.takeIf { it.amount == refund.amount }
                }
            }
        }

    /**
     * Lê o Pix e o cartão recebidos em `[from, to)`, página a página (uma chamada registrada por página). Fora do
     * formato, com mais de [MAX_PAGES] páginas ou depois do prazo total, a leitura inteira falha: nunca devolve
     * resultado parcial.
     */
    override fun transactions(
        from: Instant,
        to: Instant,
        correlationRef: String,
    ): List<ProviderTransaction> {
        val started = System.nanoTime()
        val deadline = properties.reconciliation.readDeadline.toNanos()
        val period = mapOf("inicio" to from.toString(), "fim" to to.toString())
        val pix =
            readPages(started, deadline) { index ->
                call(
                    operation = "transactions",
                    correlationRef = correlationRef,
                    method = HttpMethod.GET,
                    segments = listOf("pix"),
                    query =
                        period +
                            mapOf(
                                "paginacao.paginaAtual" to index.toString(),
                                "paginacao.itensPorPagina" to PAGE_SIZE.toString(),
                            ),
                    knownRemoteRef = correlationRef,
                ) { _, tree -> pixPageOf(tree, index) }
            }
        val card =
            readPages(started, deadline) { index ->
                call(
                    operation = "transactions",
                    correlationRef = correlationRef,
                    method = HttpMethod.GET,
                    segments = listOf("v1", "payments", "search"),
                    query =
                        mapOf(
                            "range" to "date_approved",
                            "begin_date" to from.toString(),
                            "end_date" to to.toString(),
                            "offset" to (index * PAGE_SIZE).toString(),
                            "limit" to PAGE_SIZE.toString(),
                        ),
                    knownRemoteRef = correlationRef,
                ) { _, tree -> paymentsSearchPageOf(tree, index * PAGE_SIZE, PAGE_SIZE) }
            }
        return pix + card
    }

    /** Lê as páginas de uma fonte até a última dita pelo provedor; falha com mais de [MAX_PAGES] ou fora do prazo. */
    private fun readPages(
        started: Long,
        deadline: Long,
        read: (Int) -> TransactionPage,
    ): List<ProviderTransaction> {
        val result = mutableListOf<ProviderTransaction>()
        var index = 0
        var pages: Int
        do {
            val page = read(index)
            pages = page.pages
            if (pages > MAX_PAGES) throw readFailure(ProviderFailure.UNKNOWN_OUTCOME, "acima de $MAX_PAGES páginas")
            if (System.nanoTime() - started > deadline) {
                throw readFailure(ProviderFailure.UNAVAILABLE, "prazo total estourado")
            }
            result += page.items
            index++
        } while (index < pages)
        return result
    }

    private fun readFailure(
        failure: ProviderFailure,
        reason: String,
    ): PaymentProviderException {
        log.warn("Pagamentos {} transactions: leitura abandonada ({})", code, reason)
        return PaymentProviderException(failure, null, "transactions")
    }

    /**
     * Faz uma chamada: [parse] extrai o resultado do status e do JSON da resposta (`null`, ou uma exceção dos tipos da
     * porta, é resposta ambígua ou incompleta), e [remoteRefOf] ou [knownRemoteRef] dão a referência que vai ao
     * registro. Só os [acceptedStatuses] chegam ao [parse]; qualquer outro status é a falha dele.
     */
    @Suppress("LongParameterList", "ThrowsCount", "TooGenericExceptionCaught", "CyclomaticComplexMethod")
    private fun <T : Any> call(
        operation: String,
        correlationRef: String,
        method: HttpMethod,
        segments: List<String>,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
        query: Map<String, String> = emptyMap(),
        acceptedStatuses: Collection<Int> = HTTP_OK_RANGE.toList(),
        knownRemoteRef: String,
        remoteRefOf: (T) -> String? = { null },
        parse: (Int, JsonNode?) -> T?,
    ): T {
        // Ler a conexão é antes do envio: se falhar, nada saiu. Só a classe vai ao log, e a exceção não é encadeada.
        val connection =
            try {
                connections.current(code)
            } catch (e: RuntimeException) {
                log.warn("Pagamentos {} {}: leitura da conexão falhou ({})", code, operation, e.javaClass.simpleName)
                throw PaymentProviderException(ProviderFailure.INTERNAL_ERROR, null, operation)
            } ?: throw PaymentProviderException(ProviderFailure.NOT_CONFIGURED, null, operation)
        val recorder = CallRecorder(log, integrationLog, code, connection, operation, correlationRef)

        fun fail(
            failure: ProviderFailure,
            status: Int?,
        ): Nothing {
            recorder.record(failure.name, status, knownRemoteRef)
            throw PaymentProviderException(failure, status, operation)
        }

        // Montar a URL é antes do envio: se falhar, nada saiu.
        val uri =
            try {
                requestUri(connection.baseUrl, segments, query)
            } catch (e: RuntimeException) {
                log.warn(
                    "Pagamentos {} {}: montagem da requisição falhou ({})",
                    code,
                    operation,
                    e.javaClass.simpleName,
                )
                fail(ProviderFailure.INTERNAL_ERROR, null)
            }
        val reply =
            try {
                client(connection).sendRequest(connection, method, uri, body, headers)
            } catch (e: RuntimeException) {
                // Só a classe: a mensagem e a causa do cliente HTTP podem trazer o corpo da resposta.
                log.warn("Pagamentos {} {}: falha no envio ({})", code, operation, e.javaClass.simpleName)
                fail(sendFailure(e, write = method != HttpMethod.GET), null)
            }
        // O corpo de um erro nunca é interpretado nem registrado: o texto do provedor pode ecoar o `Authorization` ou
        // dado do pagador.
        if (reply.status !in acceptedStatuses) fail(failureOf(reply.status), reply.status)
        // Acima do limite, o que foi lido é só um pedaço da resposta: nunca é interpretado como ela inteira.
        if (!reply.complete) fail(ProviderFailure.UNKNOWN_OUTCOME, reply.status)
        val result =
            try {
                parse(reply.status, readTree(reply.body))
            } catch (_: RuntimeException) {
                null
            } ?: fail(ProviderFailure.UNKNOWN_OUTCOME, reply.status)
        recorder.record(CallRecorder.SUCCESS, reply.status, remoteRefOf(result) ?: knownRemoteRef)
        return result
    }

    private fun TerminalOperationStatus.isCaptureOf(capture: TerminalOperationCapture): Boolean =
        orderId == capture.orderId &&
            state == TerminalOperationState.APPROVED &&
            this.capture == TerminalCaptureMode.MANUAL &&
            payment?.amount == capture.amount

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
        private const val HTTP_OK = 200
        private const val HTTP_ACCEPTED = 202
        private const val HTTP_CONFLICT = 409

        /** As páginas das transações do período: o tamanho e o máximo por fonte (D2 da E05 do M7). */
        const val PAGE_SIZE = 100
        const val MAX_PAGES = 50
    }
}
