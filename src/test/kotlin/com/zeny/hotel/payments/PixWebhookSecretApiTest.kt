package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.support.AbstractBeanDefinition
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * A geração do segredo do webhook de um provedor integrado (D5 da E02 do M7): `201` com o segredo `zpw_` uma única vez,
 * `Cache-Control: no-store` e o `ETag` novo; `If-Match` obrigatório; só com `payments.settings.manage`; o banco guarda
 * só o SHA-256 (único) e um `webhook_credential_id` novo a cada geração; o `GET` mostra só `webhookSecretSet`; o
 * `clear-credentials` o apaga; a trilha e o log nunca levam o segredo. O executor das verificações é qualificado e não
 * tira o `applicationTaskExecutor` do lugar.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = [FakePspIntegrationTest.ALLOW_FAKE])
@ExtendWith(OutputCaptureExtension::class)
class PixWebhookSecretApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val context: ConfigurableApplicationContext,
) {
    private fun settingsPath(code: Any) = "/api/v1/payment-providers/$code/settings"

    @BeforeEach
    @AfterEach
    fun resetRows() {
        jdbc.resetWebhookSecrets()
        jdbc
            .sql(
                "UPDATE payments.provider_settings SET environment = 'HOMOLOGATION', client_id = NULL, " +
                    "client_secret = NULL, enabled = FALSE WHERE code = 'TEST_PSP'",
            ).update()
    }

    @Test
    fun `the secret is returned once with no-store and a new ETag, and only its hash is stored`(
        output: CapturedOutput,
    ): Unit =
        with(iam) {
            val logStart = output.all.length
            val etag = etagOf(TEST_PSP)

            val response = call(POST, webhookSecretPath(TEST_PSP), asAdmin(), ifMatch = etag)

            response.status shouldBe CREATED
            response.getHeader(HttpHeaders.CACHE_CONTROL).shouldNotBeNull() shouldContain "no-store"
            val newEtag = response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
            newEtag shouldNotBe etag
            val secret = json(response)["secret"].asString()
            secret shouldStartWith "zpw_"
            secret shouldMatch Regex("^zpw_[A-Za-z0-9_-]{43}$")
            val stored = storedWebhook(TEST_PSP)
            stored.hash shouldBe sha256(secret)
            stored.credentialId.shouldNotBeNull()
            stored.generation shouldBe 1L
            val read = call(GET, settingsPath(TEST_PSP), asAdmin())
            read.getHeader(HttpHeaders.ETAG) shouldBe newEtag
            val body = read.ok()
            body["webhookSecretSet"].asBoolean() shouldBe true
            read.getContentAsString(Charsets.UTF_8) shouldNotContain secret
            output.all.substring(logStart) shouldNotContain secret
        }

    @Test
    fun `a new secret replaces the hash and the credential id, and clear-credentials erases it`(): Unit =
        with(iam) {
            val first = generateWebhookSecret(TEST_PSP)
            val before = storedWebhook(TEST_PSP)

            val second = generateWebhookSecret(TEST_PSP)

            second shouldNotBe first
            val after = storedWebhook(TEST_PSP)
            after.hash shouldBe sha256(second)
            after.credentialId shouldNotBe before.credentialId
            after.generation shouldBe 2L
            call(GET, settingsPath(TEST_PSP), asAdmin()).ok()["webhookSecretSet"].asBoolean() shouldBe true

            val clear = call(POST, "${settingsPath(TEST_PSP)}/clear-credentials", asAdmin(), ifMatch = etagOf(TEST_PSP))

            clear.ok()["webhookSecretSet"].asBoolean() shouldBe false
            val cleared = storedWebhook(TEST_PSP)
            cleared.hash.shouldBeNull()
            cleared.credentialId.shouldBeNull()
        }

    @Test
    fun `the hash is unique in the database`() {
        val hash = "a".repeat(HASH_LENGTH)
        jdbc
            .sql(
                "UPDATE payments.provider_settings SET webhook_secret_hash = :hash, webhook_credential_id = :id " +
                    "WHERE code = 'FAKE_PSP'",
            ).param("hash", hash)
            .param("id", UUID.randomUUID())
            .update()

        val duplicate =
            runCatching {
                jdbc
                    .sql(
                        "UPDATE payments.provider_settings SET webhook_secret_hash = :hash, " +
                            "webhook_credential_id = :id WHERE code = 'TEST_PSP'",
                    ).param("hash", hash)
                    .param("id", UUID.randomUUID())
                    .update()
            }

        duplicate.isFailure shouldBe true
    }

    @Test
    fun `the If-Match is required and must be current`(): Unit =
        with(iam) {
            call(POST, webhookSecretPath(TEST_PSP), asAdmin()).problem(PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED")
            call(POST, webhookSecretPath(TEST_PSP), asAdmin(), ifMatch = "\"999\"")
                .problem(PRECONDITION_FAILED, "PRECONDITION_FAILED")
            storedWebhook(TEST_PSP).hash.shouldBeNull()
        }

    @Test
    fun `without payments settings manage the generation is 403 and nothing changes`(): Unit =
        with(iam) {
            val user = createUserWith(TestGrant(integrationManage(), ALL))
            val etag = etagOf(TEST_PSP)

            call(POST, webhookSecretPath(TEST_PSP), asTestUser(user), ifMatch = etag)
                .problem(FORBIDDEN, "PERMISSION_DENIED")

            storedWebhook(TEST_PSP).hash.shouldBeNull()
            etagOf(TEST_PSP) shouldBe etag
        }

    @Test
    fun `an unknown or manual provider is 404`(): Unit =
        with(iam) {
            call(POST, webhookSecretPath("NO_SUCH_PSP"), asAdmin(), ifMatch = "\"0\"")
                .problem(NOT_FOUND, "PAYMENT_PROVIDER_NOT_FOUND")
            call(POST, webhookSecretPath("MANUAL"), asAdmin(), ifMatch = "\"0\"")
                .problem(NOT_FOUND, "PAYMENT_PROVIDER_NOT_FOUND")
        }

    @Test
    fun `a provider without webhook refuses the secret with 422, and its webhook path is always 401`(): Unit =
        with(iam) {
            val etag = etagOf(ITAU)

            call(POST, webhookSecretPath(ITAU), asAdmin(), ifMatch = etag)
                .problem(UNPROCESSABLE, "PAYMENT_PROVIDER_WEBHOOK_NOT_SUPPORTED")

            storedWebhook(ITAU).hash.shouldBeNull()
            etagOf(ITAU) shouldBe etag
            context
                .getBean(MockMvc::class.java)
                .pixWebhook(ITAU, "zpw_" + "A".repeat(SECRET_LENGTH), pixWebhookBody())
                .status shouldBe UNAUTHORIZED
        }

    @Test
    fun `the trail records the generation without the secret`(): Unit =
        with(iam) {
            val secret = generateWebhookSecret(TEST_PSP)

            val entry = trail("payments.provider-settings.webhook-secret").first()

            entry.userId shouldBe adminId()
            val text = entry.before.orEmpty() + entry.after.shouldNotBeNull()
            text shouldNotContain secret
            text shouldNotContain sha256(secret)
            text shouldNotContain storedWebhook(TEST_PSP).credentialId.toString()
            text shouldContain "webhookSecretSet"
            entry.before.shouldNotBeNull() shouldNotBe entry.after
        }

    @Test
    fun `the checks executor is qualified and the application task executor stays the default`() {
        val beans = context.beanFactory as ConfigurableListableBeanFactory

        fun defaultCandidate(name: String) =
            (beans.getBeanDefinition(name) as AbstractBeanDefinition).isDefaultCandidate

        defaultCandidate(SynchronousPixChecks.BEAN) shouldBe false
        val executors = beans.getBeanNamesForType(java.util.concurrent.Executor::class.java).filter(::defaultCandidate)
        executors shouldContain "applicationTaskExecutor"
        executors shouldNotContain SynchronousPixChecks.BEAN
    }

    private data class StoredWebhook(
        val hash: String?,
        val credentialId: UUID?,
        val generation: Long,
    )

    private fun storedWebhook(code: PaymentProviderCode): StoredWebhook =
        jdbc
            .sql(
                "SELECT webhook_secret_hash, webhook_credential_id, webhook_secret_generation " +
                    "FROM payments.provider_settings WHERE code = :code",
            ).param("code", code.value)
            .query { rs, _ ->
                StoredWebhook(
                    rs.getString(1),
                    rs.getObject(2, UUID::class.java),
                    rs.getLong(3),
                )
            }.single()

    private data class TrailRow(
        val userId: UUID?,
        val before: String?,
        val after: String?,
    )

    private fun trail(action: String): List<TrailRow> =
        jdbc
            .sql(
                "SELECT user_id, CAST(before_state AS text) AS b, CAST(after_state AS text) AS a " +
                    "FROM audit.audit_entry WHERE action = :action AND entity_id = 'TEST_PSP' " +
                    "ORDER BY occurred_at DESC, id DESC",
            ).param("action", action)
            .query {
                rs,
                _,
                ->
                TrailRow(rs.getObject("user_id", UUID::class.java), rs.getString("b"), rs.getString("a"))
            }.list()

    private fun IamTestSupport.etagOf(code: PaymentProviderCode): String {
        val response = call(GET, settingsPath(code), asAdmin())
        response.status shouldBe OK
        return response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
    }

    private fun integrationManage() =
        PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.INTEGRATION_MANAGE }

    private fun sha256(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

    private companion object {
        const val OK = 200
        const val CREATED = 201
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val UNAUTHORIZED = 401
        const val UNPROCESSABLE = 422
        const val SECRET_LENGTH = 43
        val ITAU = PaymentProviderCode("ITAU")
        const val PRECONDITION_FAILED = 412
        const val PRECONDITION_REQUIRED = 428
        const val HASH_LENGTH = 64
    }
}
