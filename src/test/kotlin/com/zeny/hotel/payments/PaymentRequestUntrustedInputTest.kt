package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.application.IntegratedPaymentProviders
import com.zeny.hotel.payments.application.PaymentIntentStore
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
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.domain.ProviderRequestStatus
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/**
 * Entrada externa não confiável e vazamento nos caminhos novos do envio ao provedor (E14 do M7), atacados pelo
 * testador: toda resposta da consulta malformada, incompleta ou que não casa (cobrança e devolução) é ambígua, vira
 * `UNKNOWN_OUTCOME` com a marca, sem criação, e nada do corpo vai ao log nem à trilha; e o alerta e a trilha da falha
 * permanente, da 8ª falha temporária e das falhas locais não levam credencial, corpo do provedor, nome do pagador,
 * copia-e-cola nem referência.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class)
@TestPropertySource(properties = [FAKE_PSP_SHORT_READ_TIMEOUT])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans do envio e do apoio
class PaymentRequestUntrustedInputTest(
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val refundStore: PaymentRefundStore,
    @Autowired private val connections: PaymentProviderConnectionSource,
    @Autowired private val integrated: IntegratedPaymentProviders,
    @Autowired private val recorder: PaymentRequestRecorder,
    @Autowired private val properties: PaymentsProperties,
    @Autowired transactions: TransactionTemplate,
    @Autowired requests: PaymentRequests,
    @Autowired refunds: PaymentRefunds,
) : FakePspIntegrationTest() {
    private val fixtures = PaymentRequestSendFixtures(intents, refunds, requests, store, transactions, jdbc, clock)

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a malformed, incomplete or mismatched charge on the query is ambiguous, creates nothing and leaks nothing`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val bodies =
            listOf<(String) -> String>(
                { txid -> withPayer(FakePspTestServer.charge(otherTxid(txid), "ATIVA", AMOUNT)) },
                { txid -> withPayer(FakePspTestServer.charge(txid, "ATIVA", "149.99")) },
                { txid -> withPayer(FakePspTestServer.charge(txid, "PAGA_POR_$PAYER", AMOUNT)) },
                { _ -> "" },
                { _ -> "<html>$PAYER $CPF</html>" },
                { txid -> """{"txid":"$txid","status":"ATIVA","devedor":{"nome":"$PAYER","cpf":"$CPF"}}""" },
                { txid -> """{"txid":"$txid","status":"ATIVA","valor":{"original":150.00},"nome":"$PAYER"}""" },
                { _ -> """["$PAYER"]""" },
                { txid ->
                    FakePspTestServer.charge(
                        txid,
                        "CONCLUIDA",
                        AMOUNT,
                        """[{"endToEndId":"${PaymentIntentFixtures.endToEndId()}","txid":"$txid",""" +
                            """"valor":"$AMOUNT","horario":"ontem $PAYER"}]""",
                    )
                },
            )
        val charges = bodies.map { fixtures.charge() }
        charges.forEach { fixtures.claimWithoutResult(it.id) }
        clock.advance(Duration.ofMinutes(2))

        for ((index, charge) in charges.withIndex()) {
            FakePspServed.stub("GET", charge.path, OK, bodies[index](charge.txid))
            withClue("corpo ${index + 1}") {
                sender.send(charge.id) shouldBe
                    RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + Duration.ofMinutes(1))
                val row = fixtures.row(charge.id)
                row.status shouldBe ProviderRequestStatus.PENDING
                row.inFlight shouldBe true
                row.remoteRef shouldBe null
                FakePspServed.count("GET", charge.path) shouldBe 1
                FakePspServed.count("PUT", charge.path) shouldBe 0
                assertClean(fixtures.trail(charge.id).flatMap { listOf(it.before, it.after) }, charge.txid)
            }
        }
        assertClean(listOf(output.all.substring(start)))
    }

    @Test
    fun `a malformed, incomplete or mismatched refund on the query is ambiguous, creates nothing and leaks nothing`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val returnId = "D12345678202611211100abcdefghijk"
        val bodies =
            listOf<(String) -> String>(
                { ref -> FakePspTestServer.refund(ref.reversed(), returnId, AMOUNT, "DEVOLVIDO") },
                { ref -> FakePspTestServer.refund(ref, returnId, "149.99", "DEVOLVIDO") },
                { ref -> FakePspTestServer.refund(ref, returnId, AMOUNT, "DEVOLVIDO_A_$PAYER") },
                { _ -> "" },
                { _ -> "$PAYER $CPF" },
                { ref -> """{"id":"$ref","valor":"$AMOUNT","status":"DEVOLVIDO","nome":"$PAYER"}""" },
                { ref -> FakePspTestServer.refund(ref, "$PAYER $CPF", AMOUNT, "DEVOLVIDO") },
                { ref -> FakePspTestServer.refund(ref, returnId, "0.00", "DEVOLVIDO") },
            )
        val found = bodies.map { fixtures.refund() }
        found.forEach { fixtures.claimWithoutResult(it.id) }
        clock.advance(Duration.ofMinutes(2))

        for ((index, refund) in found.withIndex()) {
            FakePspServed.stub("GET", refund.path, OK, bodies[index](refund.reference))
            withClue("corpo ${index + 1}") {
                sender.send(refund.id) shouldBe
                    RequestSendOutcome.Retrying("UNKNOWN_OUTCOME", fixtures.now() + Duration.ofMinutes(1))
                val row = fixtures.row(refund.id)
                row.status shouldBe ProviderRequestStatus.PENDING
                row.inFlight shouldBe true
                row.remoteRef shouldBe null
                FakePspServed.count("GET", refund.path) shouldBe 1
                FakePspServed.count("PUT", refund.path) shouldBe 0
                assertClean(fixtures.trail(refund.id).flatMap { listOf(it.before, it.after) }, refund.reference)
            }
        }
        assertClean(listOf(output.all.substring(start)))
    }

    @Test
    fun `the alert and the trail of the new failure paths carry no secret, provider body, payer or reference`(
        output: CapturedOutput,
    ) {
        val start = output.all.length
        val manager = iam.createUserWith(TestGrant(INTEGRATION_MANAGE, ALL)).id
        val leakyBody =
            """{"detail":"$PAYER $CPF ${FakePspTestServer.bearer}","pixCopiaECola":"$COPY_PASTE"}"""

        // Falha permanente (400) com corpo que vaza.
        val permanent = fixtures.charge()
        FakePspServed.stub("PUT", permanent.path, 400, leakyBody)
        sender.send(permanent.id) shouldBe RequestSendOutcome.Failed("VALIDATION")

        // 8ª falha temporária: 503 na escrita e depois na consulta, sempre com corpo que vaza.
        val exhausted = fixtures.charge()
        FakePspServed.stub("PUT", exhausted.path, 503, leakyBody)
        FakePspServed.stub("GET", exhausted.path, 503, leakyBody)
        repeat(MAX_ATTEMPTS - 1) {
            sender.send(exhausted.id)
            clock.advance(Duration.ofHours(1))
        }
        sender.send(exhausted.id) shouldBe RequestSendOutcome.Failed("UNKNOWN_OUTCOME")

        // Falhas locais.
        val invalid = fixtures.refundWithoutEndToEndId()
        sender.send(invalid) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        val missing = fixtures.charge()
        senderWithoutCapability().send(missing.id) shouldBe RequestSendOutcome.Failed("CAPABILITY_MISSING")

        val alerts =
            jdbc
                .sql(
                    "SELECT n::text FROM notifications.notification n " +
                        "WHERE type = 'notifications.integration-failure' AND recipient_id = :user",
                ).param("user", manager.value)
                .query(String::class.java)
                .list()
        alerts.size shouldBe 4
        val references = listOf(permanent.txid, exhausted.txid, missing.txid)
        assertClean(alerts, *references.toTypedArray())
        for (id in listOf(permanent.id, exhausted.id, invalid, missing.id)) {
            val trail = fixtures.trail(id)
            trail.shouldNotBeEmpty()
            assertClean(trail.flatMap { listOf(it.before, it.after) }, *references.toTypedArray())
        }
        assertClean(listOf(output.all.substring(start)))
        recipientIsManager(manager)
    }

    private fun recipientIsManager(manager: UserId) {
        jdbc
            .sql("SELECT count(*) FROM notifications.notification WHERE recipient_id = :user")
            .param("user", manager.value)
            .query(Long::class.java)
            .single() shouldBe 4L
    }

    private fun senderWithoutCapability(): PaymentRequestSender {
        val providers = PaymentProviders(emptyList(), emptyList())
        val handlers =
            ProviderRequestHandlers(
                listOf(
                    PixChargeRequestHandler(intents, providers, clock),
                    RefundRequestHandler(intents, refundStore, providers),
                ),
            )
        return PaymentRequestSender(store, connections, integrated, recorder, handlers, clock, properties)
    }

    /** Nenhum texto leva credencial, `Authorization`, dado do pagador, copia-e-cola nem as [references]. */
    private fun assertClean(
        texts: List<String?>,
        vararg references: String,
    ) {
        for (text in texts.filterNotNull()) {
            text shouldNotContain FakePspTestServer.CLIENT_ID
            text shouldNotContain FakePspTestServer.CLIENT_SECRET
            text shouldNotContain FakePspTestServer.bearer.removePrefix("Bearer ")
            text shouldNotContain PAYER
            text shouldNotContain CPF
            text shouldNotContain COPY_PASTE
            text shouldNotContain "00020126"
            text shouldNotContain "ontem"
            references.forEach { text shouldNotContain it }
        }
    }

    private fun withPayer(charge: String): String =
        charge.removeSuffix("}") + ""","devedor":{"nome":"$PAYER","cpf":"$CPF"}}"""

    private fun otherTxid(txid: String): String = txid.dropLast(1) + if (txid.last() == 'a') "b" else "a"

    private companion object {
        const val AMOUNT = PaymentRequestSendFixtures.AMOUNT
        const val OK = 200
        const val MAX_ATTEMPTS = 8
        const val PAYER = "Maria Souza"
        const val CPF = "12345678909"
        const val COPY_PASTE = "00020126vazamento"
        val INTEGRATION_MANAGE =
            PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE }
    }
}
