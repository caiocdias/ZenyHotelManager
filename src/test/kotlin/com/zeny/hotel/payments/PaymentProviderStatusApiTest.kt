package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest.Companion.FAKE_PSP
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_ACQUIRER
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentIntentStore
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.application.PaymentProviderRequestStore
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.domain.PaymentIntent
import com.zeny.hotel.payments.domain.PaymentProviderRequest
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.GET
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * O status de um provedor integrado pela API (D10 da E01 do M7): configurado, ligado, o ambiente e os instantes do
 * último sucesso e da última falha **desse ambiente**, lidos do registro de chamadas; `null` sem registro; e as
 * contagens dos pedidos ao provedor por situação e com a marca de escrita em curso (D8 da E14). Exige
 * `payments.integration.manage`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@Suppress("LongParameterList") // os beans que o teste usa
class PaymentProviderStatusApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val provider: FakePspPaymentProvider,
    @Autowired private val integrationLog: PaymentIntegrationLog,
    @Autowired private val store: PaymentProviderRequestStore,
    @Autowired private val intents: PaymentIntentStore,
    @Autowired private val transactions: TransactionTemplate,
) : FakePspIntegrationTest() {
    private val policy = PaymentRetryPolicy()

    private fun path(code: Any) = "/api/v1/payment-providers/$code/status"

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        iam.enableFakePsp()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        FakePspTestServer.reset()
    }

    @Test
    fun `a provider never called has null instants, not 500`(): Unit =
        with(iam) {
            val body = call(GET, path(TEST_PSP), asAdmin()).ok()

            body["configured"].asBoolean() shouldBe false
            body["enabled"].asBoolean() shouldBe false
            body["environment"].asString() shouldBe "HOMOLOGATION"
            body["lastSuccessAt"].isNull shouldBe true
            body["lastFailureAt"].isNull shouldBe true
            body["lastFailureOutcome"].isNull shouldBe true
        }

    @Test
    fun `after a success and a failure the status has both instants and the failure outcome`(): Unit =
        with(iam) {
            val before = Instant.now().minusSeconds(1)
            val txid = PaymentIdentifiers.newServerReference()
            FakePspTestServer.stubCharge(txid, FakePspTestServer.charge(txid, "ATIVA", "10.00"))
            provider.charge(txid, "status-ok")
            FakePspTestServer.reset()
            FakePspTestServer.stubAny(401, "{}")
            shouldThrow<PaymentProviderException> { provider.charge(txid, "status-no") }

            val body = call(GET, path(FAKE_PSP), asAdmin()).ok()

            body["configured"].asBoolean() shouldBe true
            body["enabled"].asBoolean() shouldBe true
            body["environment"].asString() shouldBe "HOMOLOGATION"
            Instant.parse(body["lastSuccessAt"].asString()).isAfter(before) shouldBe true
            Instant.parse(body["lastFailureAt"].asString()).isAfter(before) shouldBe true
            body["lastFailureOutcome"].asString() shouldBe "UNAUTHORIZED"
        }

    @Test
    fun `records of the other environment and of other providers do not enter the status`(): Unit =
        with(iam) {
            integrationLog.record(entry("HOMOLOGATION", "SUCCESS", FAKE_PSP))
            integrationLog.record(entry("HOMOLOGATION", "VALIDATION", FAKE_PSP))
            val before = call(GET, path(FAKE_PSP), asAdmin()).ok()

            integrationLog.record(entry("PRODUCTION", "SUCCESS", FAKE_PSP))
            integrationLog.record(entry("PRODUCTION", "UNAVAILABLE", FAKE_PSP))
            integrationLog.record(entry("HOMOLOGATION", "SERVER_ERROR", PaymentProviderCode("OTHER_PSP")))
            val after = call(GET, path(FAKE_PSP), asAdmin()).ok()

            after["lastSuccessAt"] shouldBe before["lastSuccessAt"]
            after["lastFailureAt"] shouldBe before["lastFailureAt"]
            after["lastFailureOutcome"].asString() shouldBe "VALIDATION"
        }

    @Test
    fun `a provider without requests has zero request counts`(): Unit =
        with(iam) {
            val requests = call(GET, path(TEST_ACQUIRER), asAdmin()).ok()["requests"]

            listOf("pending", "sent", "failed", "dismissed", "inFlight").forEach { requests[it].asLong() shouldBe 0L }
        }

    @Test
    fun `the request counts follow the requests of the provider, and a dismissed mark is not in flight`(): Unit =
        with(iam) {
            val before = counts()

            request()
            request().also { claim(it.id) }
            request().also {
                claim(it.id)
                change(it.id) { r -> r.markSent(PaymentIdentifiers.newServerReference(), Instant.now()) }
            }
            request().also {
                claim(it.id)
                change(it.id) { r -> r.recordFailure("UNKNOWN_OUTCOME", true, false, Instant.now(), policy) }
            }
            request().also {
                claim(it.id)
                change(it.id) { r -> r.recordFailure("FORBIDDEN", true, false, Instant.now(), policy) }
                change(it.id) { r -> r.dismiss(Instant.now()) }
            }

            val after = counts()
            after.keys.associateWith { after.getValue(it) - before.getValue(it) } shouldBe
                mapOf("pending" to 2L, "sent" to 1L, "failed" to 1L, "dismissed" to 1L, "inFlight" to 2L)
        }

    @Test
    fun `only payments integration manage reads it, an unknown code or MANUAL is 404, a bad code 400`(): Unit =
        with(iam) {
            val settingsOnly = createUserWith(TestGrant(definition(PaymentsPermissions.SETTINGS_MANAGE), ALL))
            call(GET, path(FAKE_PSP), asTestUser(settingsOnly)).problem(403, "PERMISSION_DENIED")
            call(GET, path("NO_SUCH_PSP"), asTestUser(settingsOnly)).problem(403, "PERMISSION_DENIED")
            mockMvc
                .get(path(FAKE_PSP))
                .andReturn()
                .response.status shouldBe 401

            val manager = createUserWith(TestGrant(definition(PaymentsPermissions.INTEGRATION_MANAGE), ALL))
            call(GET, path(FAKE_PSP), asTestUser(manager)).ok()["enabled"].asBoolean() shouldBe true
            for (code in listOf("NO_SUCH_PSP", "MANUAL")) {
                call(GET, path(code), asTestUser(manager)).problem(404, "PAYMENT_PROVIDER_NOT_FOUND")
            }
            call(GET, path("fake_psp"), asTestUser(manager)).problem(400, "VALIDATION_FAILED")
        }

    private fun counts(): Map<String, Long> =
        with(iam) {
            val requests = call(GET, path(TEST_PSP), asAdmin()).ok()["requests"]
            listOf("pending", "sent", "failed", "dismissed", "inFlight").associateWith { requests[it].asLong() }
        }

    /** Um pedido de cobrança pendente novo do `TEST_PSP`, com a intenção dele. */
    private fun request(): PaymentProviderRequest =
        checkNotNull(
            transactions.execute {
                val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
                val intent =
                    PaymentIntent
                        .start(
                            PaymentIntentFixtures.PURPOSE,
                            PaymentTarget("test.target", UuidV7.generate()),
                            Money.of("10.00"),
                            TEST_PSP,
                            null,
                            now,
                            now + Duration.ofHours(1),
                        ).apply { markPending(PaymentIdentifiers.newServerReference()) }
                intents.add(intent)
                intents.flush()
                store.recordIfAbsent(
                    PaymentProviderRequest.charge(intent.id, TEST_PSP, checkNotNull(intent.providerReference), now),
                )
            },
        )

    private fun claim(id: UUID) {
        val now = Instant.now()
        checkNotNull(store.tryClaimWrite(id, now, now + Duration.ofMinutes(1), PaymentProviderEnvironment.HOMOLOGATION))
    }

    private fun change(
        id: UUID,
        transition: (PaymentProviderRequest) -> Unit,
    ) {
        transactions.executeWithoutResult {
            val request = checkNotNull(store.findForUpdate(id))
            transition(request)
            store.save(request)
        }
    }

    private fun entry(
        environment: String,
        outcome: String,
        provider: PaymentProviderCode,
    ) = PaymentIntegrationCall(
        provider = provider,
        operation = "charge",
        environment = PaymentProviderEnvironment.valueOf(environment),
        outcome = outcome,
        httpStatus = 200,
        durationMs = 5,
        correlationRef = UUID.randomUUID().toString(),
        remoteRef = null,
    )

    private fun definition(code: com.zeny.hotel.shared.PermissionCode) =
        PaymentsPermissions.permissions.single { it.code == code }
}
