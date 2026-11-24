package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.application.ExpiryProof
import com.zeny.hotel.payments.application.PaymentIntentService
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.application.PaymentRequestSender
import com.zeny.hotel.payments.application.PixChargeChecks
import com.zeny.hotel.payments.application.PixCheckOutcome
import com.zeny.hotel.payments.application.RequestSendOutcome
import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.Executor

/**
 * A expiração com prova (D4 da E02 do M7) em cada estado do pedido da cobrança: `SENT` (consulta antes de vencer, só
 * além da margem), paga ainda pendente e notada depois do vencimento (confirma), paga depois de vencida (divergência,
 * sem evento), nunca enviada (sem conexão, `FAILED` local, `DISMISSED`: vence sem consultar, e o envio posterior cai em
 * `REQUEST_INVALID`) e marcada sem `SENT` (consulta; o `404` prova que não existe). O aviso tardio de cobrança vencida
 * ainda ativa no provedor só limpa o aviso, e a pendente ainda não enviada com aviso não repete a cada rodada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@Suppress("LongParameterList") // os beans da verificação, do envio e do apoio
class PixExpirationTest(
    @Autowired private val checks: PixChargeChecks,
    @Autowired private val sender: PaymentRequestSender,
    @Autowired private val requests: PaymentProviderRequestStore,
    @Autowired private val expirations: PaymentIntentService,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val clock: MutableClock,
    @Autowired payments: PaymentsApi,
    @Autowired intents: PaymentIntentStore,
    @Autowired transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    // O mesmo contexto dos demais testes do webhook e da verificação.
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private val charges = PixChargeTestFixtures(payments, jdbc, clock)
    private val trails = PaymentIntentFixtures(intents, transactions, jdbc)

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
    fun `a sent charge still active expires only beyond the grace, audited as the system`() {
        val charge = charges.sent(Duration.ofMinutes(1))
        charges.stubActive(charge.txid)
        clock.advance(Duration.ofMinutes(2))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.StillPending
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING

        clock.advance(Duration.ofMinutes(2))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        charges.queries(charge.txid) shouldBe 2
        val trail = trails.trail(EXPIRE_ACTION, charge.intentId.value).single()
        trail.entityType shouldBe "payments.payment-intent"
        trail.userId shouldBe null
        checkNotNull(trail.before) shouldContain "\"PENDING\""
        checkNotNull(trail.after) shouldContain "\"EXPIRED\""
    }

    @Test
    fun `a charge paid while pending and noticed after the validity is confirmed`() {
        val charge = charges.sent(Duration.ofMinutes(1))
        charges.stubPaid(charge.txid)
        clock.advance(Duration.ofMinutes(10))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Confirmed

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.SUCCEEDED
        charges.succeededPublications(charge.intentId) shouldBe 1
        trails.trail(EXPIRE_ACTION, charge.intentId.value) shouldBe emptyList()
    }

    @Test
    fun `a charge paid after it expired is a PAID_AFTER_EXPIRY discrepancy, without event`() {
        val charge = charges.sent(Duration.ofMinutes(1))
        charges.stubActive(charge.txid)
        clock.advance(Duration.ofMinutes(4))
        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
        charges.stubPaid(charge.txid)
        charges.markRequested(charge.intentId)

        checks.check(charge.intentId) shouldBe
            PixCheckOutcome.Discrepancy(ConfirmationDiscrepancyKind.PAID_AFTER_EXPIRY)

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        charges.discrepancyKinds(charge.intentId) shouldBe listOf("PAID_AFTER_EXPIRY")
        charges.succeededPublications(charge.intentId) shouldBe 0
    }

    @Test
    fun `a late notice of an expired charge still active at the provider clears the notice without discrepancy`() {
        val charge = charges.sent(Duration.ofMinutes(1))
        charges.stubActive(charge.txid)
        clock.advance(Duration.ofMinutes(4))
        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
        charges.markRequested(charge.intentId)

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        charges.checkRow(charge.intentId).requestedAt shouldBe null
        charges.discrepancyKinds(charge.intentId) shouldBe emptyList()
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
    }

    @Test
    fun `a charge never sent for lack of connection expires without a query, and the later send is REQUEST_INVALID`() {
        val charge = charges.started(Duration.ofMinutes(1))
        jdbc.resetFakePspSettings()
        clock.advance(Duration.ofSeconds(61))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired

        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        FakePspServed.total() shouldBe 0
        trails.trail(EXPIRE_ACTION, charge.intentId.value).single().userId shouldBe null

        iam.enableFakePsp()
        val requestId = charges.requestId(charge.intentId)

        sender.send(requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")

        charges.creations(charge.txid) shouldBe 0
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `a charge whose request failed locally or was dismissed expires without a query`() {
        val failed = charges.started(Duration.ofMinutes(1))
        charges.setRequest(failed.intentId, "status = 'FAILED', last_failure = 'CAPABILITY_MISSING'")
        val dismissed = charges.started(Duration.ofMinutes(1))
        charges.setRequest(dismissed.intentId, "status = 'FAILED', last_failure = 'CAPABILITY_MISSING'")
        charges.setRequest(dismissed.intentId, "status = 'DISMISSED'")
        clock.advance(Duration.ofSeconds(61))

        listOf(failed, dismissed).forEach { charge ->
            withClue(charge.intentId) {
                checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
                charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
            }
        }
        FakePspServed.total() shouldBe 0
    }

    @Test
    fun `an unsent charge before its validity is not queried, and its notice waits without repeating every round`() {
        val charge = charges.started(Duration.ofMinutes(30))
        charges.markRequested(charge.intentId)

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        val row = charges.checkRow(charge.intentId)
        row.nextCheckAt shouldBe charges.now() + Duration.ofSeconds(30)
        checkNotNull(row.requestedAt)
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        FakePspServed.total() shouldBe 0
        // Não deixa no banco compartilhado um pedido pendente que o envio de outro teste mandaria ao WireMock.
        charges.setRequest(charge.intentId, "status = 'FAILED', last_failure = 'CAPABILITY_MISSING'")
    }

    @Test
    fun `a charge marked but never sent is queried only beyond the grace, and a 404 proves it does not exist`() {
        val charge = charges.started(Duration.ofMinutes(1))
        val requestId = charges.requestId(charge.intentId)
        checkNotNull(
            requests.tryClaimWrite(
                requestId,
                charges.now(),
                charges.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.HOMOLOGATION,
            ),
        )
        charges.stubNotFound(charge.txid)
        clock.advance(Duration.ofSeconds(61))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable
        charges.queries(charge.txid) shouldBe 0
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING

        clock.advance(Duration.ofMinutes(3))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
        charges.queries(charge.txid) shouldBe 1
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.EXPIRED
        // A conciliação seguinte acha a cobrança inexistente e não a cria: a intenção já não está pendente.
        sender.send(requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        charges.creations(charge.txid) shouldBe 0
    }

    @Test
    fun `a charge marked in another environment is neither queried nor expired by a 404`() {
        val charge = charges.started(Duration.ofMinutes(1))
        val requestId = charges.requestId(charge.intentId)
        // Marcada em produção; o administrador trocou o provedor para homologação depois da escrita.
        checkNotNull(
            requests.tryClaimWrite(
                requestId,
                charges.now(),
                charges.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.PRODUCTION,
            ),
        )
        charges.stubNotFound(charge.txid)
        clock.advance(Duration.ofMinutes(4))

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        charges.queries(charge.txid) shouldBe 0
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        charges.checkRow(charge.intentId).nextCheckAt shouldBe charges.now() + Duration.ofSeconds(30)
        // Nem a prova pelo 404 chegando de outro caminho vence: sob a trava, o ambiente da marca não é o vigente.
        expirations.expire(charge.intentId, ExpiryProof.NotFound(requestId)) shouldBe false
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING
        trails.trail(EXPIRE_ACTION, charge.intentId.value) shouldBe emptyList()
    }

    @Test
    fun `a marked charge whose write is still in the air is not expired by a 404`() {
        val charge = charges.started(Duration.ofMinutes(1))
        val requestId = charges.requestId(charge.intentId)
        clock.advance(Duration.ofMinutes(4))
        // A escrita tomada agora, com prazo vigente: o 404 da consulta pode ser anterior a ela.
        checkNotNull(
            requests.tryClaimWrite(
                requestId,
                charges.now(),
                charges.now() + Duration.ofMinutes(1),
                PaymentProviderEnvironment.HOMOLOGATION,
            ),
        )
        charges.stubNotFound(charge.txid)

        checks.check(charge.intentId) shouldBe PixCheckOutcome.NotApplicable

        charges.queries(charge.txid) shouldBe 1
        charges.status(charge.intentId) shouldBe PaymentIntentStatus.PENDING

        // Vencido o prazo da escrita, a conciliação acha a cobrança inexistente e não a cria (vencida há mais que a
        // validade), e a verificação seguinte vence a intenção.
        clock.advance(Duration.ofMinutes(2))
        sender.send(requestId) shouldBe RequestSendOutcome.Failed("REQUEST_INVALID")
        checks.check(charge.intentId) shouldBe PixCheckOutcome.Expired
        charges.creations(charge.txid) shouldBe 0
    }

    private companion object {
        const val EXPIRE_ACTION = "payments.payment-intent.expire"
    }
}
