package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.FakePspIntegrationTest.Companion.FAKE_PSP
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderException
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.payments.infrastructure.fake.FakePspPaymentProvider
import com.zeny.hotel.shared.PermissionScope.ALL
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
import java.time.Instant
import java.util.UUID

/**
 * O status de um provedor integrado pela API (D10 da E01 do M7): configurado, ligado, o ambiente e os instantes do
 * último sucesso e da última falha **desse ambiente**, lidos do registro de chamadas; `null` sem registro. Exige
 * `payments.integration.manage`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
class PaymentProviderStatusApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val provider: FakePspPaymentProvider,
    @Autowired private val integrationLog: PaymentIntegrationLog,
) : FakePspIntegrationTest() {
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
