package com.zeny.hotel.payments

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.put
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderConnection
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PaymentRefundStore
import com.zeny.hotel.payments.application.PaymentRefunds
import com.zeny.hotel.payments.application.PaymentRequestRecorder
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PaymentRequests
import com.zeny.hotel.payments.application.PixChargeRequestHandler
import com.zeny.hotel.payments.application.ProviderRequestHandlers
import com.zeny.hotel.payments.application.RefundRequestHandler
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.MutableClock
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * O prazo de leitura curto do `FAKE_PSP` nos testes do envio (E14 do M7): uma escrita com atraso acima dele fica com
 * resultado incerto (`UNKNOWN_OUTCOME`); abaixo dele, fica "no ar" o bastante para outra execução tentar o mesmo
 * pedido.
 */
const val FAKE_PSP_SHORT_READ_TIMEOUT = "zeny.payments.providers.fake-psp.read-timeout=PT2S"

/** Atraso de uma resposta que chega antes do prazo de leitura (a escrita fica no ar por esse tempo). */
const val IN_AIR_DELAY_MS = 1200

/** Atraso de uma resposta que passa do prazo de leitura (a escrita fica incerta). */
const val PAST_READ_TIMEOUT_DELAY_MS = 2600

/**
 * Os pedidos ao provedor dos testes do envio (E14 do M7): intenções do `FAKE_PSP` gravadas direto pela
 * [PaymentIntentStore], o enfileiramento pelo [PaymentRequests] e o relógio da aplicação ([clock]).
 */
@Suppress("LongParameterList") // as portas que o apoio usa
class PaymentRequestSendFixtures(
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefunds,
    private val requests: PaymentRequests,
    private val store: PaymentProviderRequestStore,
    private val transactions: TransactionTemplate,
    jdbc: JdbcClient,
    val clock: MutableClock,
) {
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)

    /** Um pedido de cobrança e o `txid` dela. */
    data class Charge(
        val id: UUID,
        val txid: String,
        val intent: PaymentIntent,
    ) {
        val path: String get() = chargePath(txid)
    }

    /** Um pedido de devolução, a referência e o `endToEndId` do Pix devolvido. */
    data class Refund(
        val id: UUID,
        val reference: String,
        val endToEndId: String,
    ) {
        val path: String get() = "${FakePspTestServer.BASE_PATH}/pix/$endToEndId/devolucao/$reference"
    }

    fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    /** Uma intenção do `FAKE_PSP` pendente, com validade de [validity], e o pedido de cobrança dela. */
    fun charge(
        amount: String = AMOUNT,
        validity: Duration = Duration.ofDays(1),
    ): Charge {
        val intent = intent(amount, validity)
        return Charge(requests.enqueueCharge(intent.id).id, checkNotNull(intent.providerReference), intent)
    }

    /** Uma intenção do `FAKE_PSP` paga, a devolução de [amount] e o pedido dela. */
    fun refund(amount: String = AMOUNT): Refund {
        val endToEndId = PaymentIntentFixtures.endToEndId()
        val intent = intent(amount, Duration.ofDays(1), endToEndId, paid = true)
        val refund = refunds.request(intent.id, Money.of(amount))
        return Refund(requests.enqueueRefund(refund.id).id, refund.reference, endToEndId)
    }

    /** O pedido de cobrança de uma intenção sem validade, gravado direto (o enfileiramento o recusaria). */
    fun chargeWithoutValidity(): Charge {
        val intent = intent(AMOUNT, validity = null)
        val reference = checkNotNull(intent.providerReference)
        val request = record(PaymentProviderRequest.charge(intent.id, intent.provider, reference, now()))
        return Charge(request.id, reference, intent)
    }

    /** O pedido de devolução de uma intenção paga sem `endToEndId`, gravado direto (o enfileiramento o recusaria). */
    fun refundWithoutEndToEndId(): UUID {
        val intent = intent(AMOUNT, Duration.ofDays(1), endToEndId = null, paid = true)
        val refund = refunds.request(intent.id, Money.of(AMOUNT))
        return record(PaymentProviderRequest.refund(intent.id, refund.id, intent.provider, refund.reference, now())).id
    }

    /**
     * Toma o pedido para a escrita sem gravar resultado nenhum, com prazo de 1 min: a queda entre a chamada e a
     * gravação. Devolve o token.
     */
    fun claimWithoutResult(
        id: UUID,
        environment: PaymentProviderEnvironment = PaymentProviderEnvironment.HOMOLOGATION,
    ): UUID = checkNotNull(store.tryClaimWrite(id, now(), now() + Duration.ofMinutes(1), environment))

    fun row(id: UUID): PaymentProviderRequest = checkNotNull(store.find(id))

    fun trail(id: UUID): List<PaymentIntentFixtures.TrailEntry> = trails.trail(SEND_ACTION, id)

    private fun record(request: PaymentProviderRequest): PaymentProviderRequest =
        checkNotNull(transactions.execute { store.recordIfAbsent(request) })

    private fun intent(
        amount: String,
        validity: Duration?,
        endToEndId: String? = null,
        paid: Boolean = false,
    ): PaymentIntent =
        checkNotNull(
            transactions.execute {
                val now = now()
                val intent =
                    PaymentIntent.start(
                        PaymentIntentFixtures.PURPOSE,
                        PaymentTarget("test.target", UuidV7.generate()),
                        Money.of(amount),
                        FAKE_PSP,
                        null,
                        now,
                        validity?.let { valid -> now + valid },
                    )
                val reference = PaymentIdentifiers.newServerReference()
                intent.markPending(reference)
                if (paid) intent.markSucceeded(reference, now, endToEndId)
                intents.add(intent)
                intents.flush()
                intent
            },
        )

    companion object {
        val FAKE_PSP = PaymentProviderCode("FAKE_PSP")
        const val AMOUNT = "150.00"
        const val SEND_ACTION = "payments.request.send"

        fun chargePath(txid: String) = "${FakePspTestServer.BASE_PATH}/cob/$txid"
    }
}

/**
 * Os pedidos que o [FakePspTestServer] serviu, contados por método e caminho por um ouvinte do WireMock: o ouvinte vê
 * também a resposta atrasada, e [await] espera por ela com prazo, sem laço de `sleep`. Zere com [clear] no começo de
 * cada teste.
 */
object FakePspServed {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val served = mutableListOf<String>()
    private const val AWAIT_SECONDS = 10L

    init {
        FakePspTestServer.server.addMockServiceRequestListener { request, _ ->
            lock.withLock {
                served += "${request.method} ${request.url}"
                changed.signalAll()
            }
        }
    }

    fun clear() = lock.withLock { served.clear() }

    fun count(
        method: String,
        path: String,
    ): Int = lock.withLock { served.count { it == "$method $path" } }

    fun total(): Int = lock.withLock { served.size }

    /** Espera até o servidor ter servido [atLeast] pedidos [method] [path] (até 10 s) e devolve a contagem. */
    fun await(
        method: String,
        path: String,
        atLeast: Int = 1,
    ): Int =
        lock.withLock {
            var remaining = TimeUnit.SECONDS.toNanos(AWAIT_SECONDS)
            while (count(method, path) < atLeast && remaining > 0) remaining = changed.awaitNanos(remaining)
            count(method, path)
        }

    /** `PUT` ou `GET` de [path] com [status], [body] e [delayMs]. */
    fun stub(
        method: String,
        path: String,
        status: Int,
        body: String = "",
        delayMs: Int = 0,
    ) {
        val response =
            aResponse()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body)
                .withFixedDelay(delayMs)
        val mapping = if (method == "PUT") put(urlEqualTo(path)) else get(urlEqualTo(path))
        FakePspTestServer.server.stubFor(mapping.willReturn(response))
    }
}

/**
 * Um envio montado à mão com os beans do contexto, mas com o `FAKE_PSP` lendo a conexão de [adapterConnections]: para
 * provocar o que o servidor de teste não provoca (conexão recusada, provedor desligado entre a conferência do envio e a
 * chamada) ou observar o instante da chamada.
 */
@Suppress("LongParameterList") // os beans do envio
class PaymentRequestSenders(
    private val store: PaymentProviderRequestStore,
    private val connections: PaymentProviderConnectionSource,
    private val integrated: IntegratedPaymentProviders,
    private val recorder: PaymentRequestRecorder,
    private val intents: PaymentIntentStore,
    private val refunds: PaymentRefundStore,
    private val integrationLog: PaymentIntegrationLog,
    private val clock: MutableClock,
    private val properties: PaymentsProperties,
) {
    fun withAdapterConnections(adapterConnections: PaymentProviderConnectionSource): PaymentRequestSender {
        val providers =
            PaymentProviders(emptyList(), listOf(FakePspPaymentProvider(adapterConnections, integrationLog)))
        val handlers =
            ProviderRequestHandlers(
                listOf(
                    PixChargeRequestHandler(intents, providers, clock),
                    RefundRequestHandler(intents, refunds, providers),
                ),
            )
        return PaymentRequestSender(store, connections, integrated, recorder, handlers, clock, properties)
    }

    /** A conexão vigente do `FAKE_PSP`, com a URL trocada por uma porta local fechada (conexão recusada). */
    fun refusingConnections(): PaymentProviderConnectionSource {
        val closedPort = ServerSocket(0).use { it.localPort }
        return PaymentProviderConnectionSource { code ->
            connections.current(code)?.let { it.copy(baseUrl = URI.create("http://127.0.0.1:$closedPort/psp/v2")) }
        }
    }

    /** A conexão vigente do `FAKE_PSP`, avisando [onCall] a cada chamada do adaptador (logo antes do HTTP). */
    fun observedConnections(onCall: () -> Unit): PaymentProviderConnectionSource =
        PaymentProviderConnectionSource { code ->
            onCall()
            connections.current(code)
        }

    companion object {
        /** O adaptador sem conexão: lança `NOT_CONFIGURED` sem chamar nada. */
        val NO_CONNECTION = PaymentProviderConnectionSource { null as PaymentProviderConnection? }
    }
}
