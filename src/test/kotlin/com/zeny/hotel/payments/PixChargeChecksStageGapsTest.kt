package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ConfirmationDiscrepancyStore
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentConfirmations
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentProviders
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixChargeRecord
import com.zeny.hotel.payments.application.PixChargeStore
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.application.PixCheckRun
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.InvalidInputException
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import jakarta.servlet.ServletContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lacunas da E02 do M7 atacadas pelo testador de etapa: o pedido marcado e nunca `SENT`, além da margem, com a
 * cobrança ativa (vence) ou paga (confirma); a prova `NeverSent` recusada sob a trava quando a escrita foi tomada
 * depois da leitura; o mesmo `endToEndId` em duas intenções (a segunda vira `DUPLICATE_END_TO_END_ID` e sai da
 * verificação); o lote do job isolado (uma intenção que lança não para as outras e é adiada); o valor não positivo da
 * cobrança; o JWT de usuário válido no webhook; e o limite de 16 KiB sem `Content-Length`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans da verificação, do envio e do apoio
class PixChargeChecksStageGapsTest(
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val requests: PaymentProviderRequestStore,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val store: PixChargeStore,
    @Autowired private val discrepancies: ConfirmationDiscrepancyStore,
    @Autowired private val confirmations: PaymentConfirmations,
    @Autowired private val providers: PaymentProviders,
    @Autowired private val properties: PaymentsProperties,
    @Autowired private val transactionManager: PlatformTransactionManager,
) : FakePspIntegrationTest() {
    // O mesmo contexto dos demais testes do webhook e da verificação.
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val charges = PixChargeTestFixtures(payments, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `a marked charge never sent, beyond the grace and still active at the provider, expires`() {
        val charge = markedNeverSent()
        charges.stubActive(charge.txid)
        clock.advance(Duration.ofMinutes(4))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired

        charges.queries(charge.txid) shouldBe 1
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        charges.creations(charge.txid) shouldBe 0
    }

    @Test
    fun `a marked charge never sent, beyond the grace and paid at the provider, is confirmed`() {
        val charge = markedNeverSent()
        charges.stubPaid(charge.txid)
        clock.advance(Duration.ofMinutes(4))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Confirmed

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.SUCCEEDED
        charges.succeededPublications(charge.intentId) shouldBe 1
        charges.creations(charge.txid) shouldBe 0
    }

    @Test
    fun `the never-sent proof does not expire an intent whose write was claimed after the read`() {
        val charge = charges.started(Duration.ofMinutes(1))
        val requestId = charges.requestId(charge.intentId)
        clock.advance(Duration.ofSeconds(61))
        // A verificação leu o pedido sem marca; a escrita é tomada antes de a expiração travar a linha.
        checkNotNull(
            requests.tryClaimWrite(
                requestId,
                charges.now(),
                charges.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.HOMOLOGATION,
            ),
        )

        expirations.expire(charge.intentId, ExpiryProof.NeverSent(requestId)) shouldBe false

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        FakePspServed.total() shouldBe 0
        // Não deixa no banco compartilhado um pedido pendente que o envio de outro teste mandaria ao WireMock.
        charges.setRequest(
            charge.intentId,
            "status = 'FAILED', last_failure = 'CAPABILITY_MISSING', claim_token = NULL, claimed_until = NULL",
        )
    }

    @Test
    fun `a payment that already confirmed another intent is DUPLICATE_END_TO_END_ID and leaves the checks`() {
        val first = charges.sent()
        val second = charges.sent()
        val endToEndId = PaymentIntentFixtures.endToEndId()
        stubPaidWith(first.txid, endToEndId)
        stubPaidWith(second.txid, endToEndId)

        checks.check(first.intentId) shouldBe PixCheckOutcome.Confirmed
        checks.check(second.intentId) shouldBe
            PixCheckOutcome.Discrepancy(ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)

        charges.status(second.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.succeededPublications(second.intentId) shouldBe 0
        charges.discrepancyKinds(second.intentId) shouldBe listOf("DUPLICATE_END_TO_END_ID")

        // Segurada: muito depois da validade, nem consulta, nem vence, nem grava de novo.
        clock.advance(Duration.ofHours(1))
        charges.markRequested(second.intentId)

        checks.check(second.intentId) shouldBe PixCheckOutcome.NotApplicable

        charges.queries(second.txid) shouldBe 1
        charges.status(second.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.discrepancyKinds(second.intentId) shouldBe listOf("DUPLICATE_END_TO_END_ID")
    }

    @Test
    fun `a check that throws in the batch does not stop the others and is postponed by the maximum`() {
        charges.parkAllChecks()
        val broken = charges.sent()
        val healthy = charges.sent()
        charges.stubPaid(broken.txid)
        charges.stubPaid(healthy.txid)
        val now = charges.now()
        // A quebrada vem primeiro no lote.
        charges.dueAt(broken.intentId, now - Duration.ofMinutes(2))
        charges.dueAt(healthy.intentId, now - Duration.ofMinutes(1))
        val failing =
            object : PixChargeStore by store {
                override fun find(intentId: PaymentIntentId): PixChargeRecord? =
                    if (intentId == broken.intentId) error("falha simulada da leitura") else store.find(intentId)
            }
        val batch =
            PixChargeChecks(
                intents,
                failing,
                discrepancies,
                confirmations,
                expirations,
                providers,
                properties,
                clock,
                transactionManager,
            )

        batch.checkDue() shouldBe PixCheckRun(checked = 2, confirmed = 1, errors = 1)

        charges.status(healthy.intentId) shouldBe PaymentIntentStatus.SUCCEEDED
        charges.status(broken.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.queries(broken.txid) shouldBe 0
        charges.checkRow(broken.intentId).nextCheckAt shouldBe charges.now() + Duration.ofMinutes(30)
    }

    @Test
    fun `a pix charge with a zero or negative amount is refused with nothing recorded`() {
        listOf("0.00", "-1.00").forEach { amount ->
            withClue(amount) {
                val target = PaymentTarget("test.target", UuidV7.generate())
                val request =
                    PixChargeRequest(PaymentIntentFixtures.PURPOSE, target, Money.of(amount), Duration.ofMinutes(30))

                shouldThrow<InvalidInputException> { payments.startPixCharge(request) }

                intentsOfTarget(target.id) shouldBe 0
            }
        }
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `a valid user JWT on the webhook path is 401 with no query`() {
        val charge = charges.sent()
        charges.stubPaid(charge.txid)
        val user = iam.createUser()
        val token = iam.loginOk(user)["accessToken"].asString()
        // O token vale para a API de usuário.
        iam.sessions(token).status shouldBe OK

        val response = mockMvc.pixWebhook(FAKE_PSP, token, pixWebhookBody(charge.txid))

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe UNAUTHORIZED }
        charges.queries(charge.txid) shouldBe 0
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.checkRow(charge.intentId).requestedAt shouldBe null
    }

    @Test
    fun `a body above 16 KiB without Content-Length is 413 and nothing is checked`() {
        val secret = iam.generateWebhookSecret(FAKE_PSP)
        val charge = charges.sent()
        charges.stubPaid(charge.txid)
        val body = """{"pix":[{"txid":"${charge.txid}"}],"x":"${"a".repeat(MAX_BODY_BYTES)}"}""".toByteArray()

        val response = mockMvc.perform(withoutContentLength(secret, body)).andReturn().response

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe PAYLOAD_TOO_LARGE }
        charges.queries(charge.txid) shouldBe 0
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `a body within 16 KiB without Content-Length is read`() {
        val secret = iam.generateWebhookSecret(FAKE_PSP)
        val charge = charges.sent()
        charges.stubActive(charge.txid)

        val body = pixWebhookBody(charge.txid).toByteArray()

        val response = mockMvc.perform(withoutContentLength(secret, body)).andReturn().response

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe NO_CONTENT }
        charges.queries(charge.txid) shouldBe 1
    }

    @Test
    fun `two simultaneous checks of intents paid by the same endToEndId confirm only one`() {
        val first = charges.sent()
        val second = charges.sent()
        val endToEndId = PaymentIntentFixtures.endToEndId()
        // As duas consultas respondem juntas, depois da barreira: as duas confirmações correm ao mesmo tempo.
        stubPaidWith(first.txid, endToEndId, SIMULTANEOUS_DELAY_MS)
        stubPaidWith(second.txid, endToEndId, SIMULTANEOUS_DELAY_MS)
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        val outcomes =
            try {
                listOf(first, second)
                    .map { charge ->
                        pool.submit<Result<PixCheckOutcome>> {
                            barrier.await(BARRIER_SECONDS, TimeUnit.SECONDS)
                            runCatching { checks.check(charge.intentId) }
                        }
                    }.map { it.get(BARRIER_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        withClue(outcomes) {
            outcomes.count { it.getOrNull() == PixCheckOutcome.Confirmed } shouldBe 1
        }
        val statuses = listOf(first, second).map { charges.status(it.intentId) }
        statuses.count { it == PaymentIntentStatus.SUCCEEDED } shouldBe 1
        val loser = listOf(first, second).single { charges.status(it.intentId) == PaymentIntentStatus.PENDING }
        // A verificação seguinte da perdedora grava a divergência (o índice barrou a corrida, ou a busca a achou).
        if (charges.discrepancyKinds(loser.intentId).isEmpty()) {
            stubPaidWith(loser.txid, endToEndId)
            checks.check(loser.intentId) shouldBe
                PixCheckOutcome.Discrepancy(ConfirmationDiscrepancyKind.DUPLICATE_END_TO_END_ID)
        }
        charges.discrepancyKinds(loser.intentId) shouldBe listOf("DUPLICATE_END_TO_END_ID")
        charges.succeededPublications(first.intentId) + charges.succeededPublications(second.intentId) shouldBe 1
    }

    /** Iniciada com validade de 1 minuto e com a escrita tomada (a marca), sem nunca chegar a `SENT`. */
    private fun markedNeverSent(): PixChargeView {
        val charge = charges.started(Duration.ofMinutes(1))
        checkNotNull(
            requests.tryClaimWrite(
                charges.requestId(charge.intentId),
                charges.now(),
                charges.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.HOMOLOGATION,
            ),
        )
        return charge
    }

    private fun stubPaidWith(
        txid: String,
        endToEndId: String,
        delayMs: Int = 0,
    ) {
        val payment = FakePspTestServer.payment(endToEndId, txid, PixChargeTestFixtures.AMOUNT)
        FakePspServed.stub(
            "GET",
            PixChargeTestFixtures.chargePath(txid),
            OK,
            FakePspTestServer.charge(txid, "CONCLUIDA", PixChargeTestFixtures.AMOUNT, "[$payment]"),
            delayMs,
        )
    }

    /**
     * O aviso do webhook com o corpo [body] e sem `Content-Length` (como num envio `chunked`): a requisição não
     * informa o tamanho, e o limite tem de vir da leitura.
     */
    private fun withoutContentLength(
        secret: String,
        body: ByteArray,
    ): RequestBuilder =
        RequestBuilder { servletContext: ServletContext ->
            val path = pixWebhookPath(FAKE_PSP)
            object : MockHttpServletRequest(servletContext, "POST", path) {
                override fun getContentLength(): Int = -1

                override fun getContentLengthLong(): Long = -1
            }.apply {
                setContent(body)
                contentType = MediaType.APPLICATION_JSON_VALUE
                addHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                addHeader(HttpHeaders.AUTHORIZATION, "Bearer $secret")
                addHeader(HttpHeaders.TRANSFER_ENCODING, "chunked")
                servletPath = path
            }
        }

    private fun intentsOfTarget(target: java.util.UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM payments.payment_intent WHERE target_id = :target")
            .param("target", target)
            .query(Long::class.java)
            .single()

    private companion object {
        const val OK = 200
        const val NO_CONTENT = 204
        const val UNAUTHORIZED = 401
        const val PAYLOAD_TOO_LARGE = 413
        const val MAX_BODY_BYTES = 16 * 1024
        const val SIMULTANEOUS_DELAY_MS = 300
        const val BARRIER_SECONDS = 30L
    }
}
