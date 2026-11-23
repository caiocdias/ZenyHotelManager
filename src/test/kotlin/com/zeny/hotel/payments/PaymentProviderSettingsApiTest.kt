package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_HOMOLOGATION_URL
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_PRODUCTION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_PRODUCTION_URL
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_READ_TIMEOUT
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.PSP_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.PSP_HOMOLOGATION_URL
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_ACQUIRER
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.application.PaymentProviderConnectionSource
import com.zeny.hotel.shared.PermissionScope.ALL
import com.zeny.hotel.shared.RoleTemplate
import com.zeny.hotel.shared.TemplateGrant
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.http.HttpMethod.PUT
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.net.URI
import java.time.Duration
import java.util.UUID

/**
 * A configuração e a credencial por provedor integrado pela API (D6 e D7 da E01 do M7): só com
 * `payments.settings.manage` (não sensível), `If-Match` obrigatório, segredo cifrado que nunca volta (só `secretSet`),
 * trilha e log sem segredo nem `clientId`, a limpeza idempotente, a trava de produção por adaptador e a conexão
 * relida a cada chamada. Os adaptadores são os de teste ([IntegratedProvidersTestConfiguration]); o banco é
 * compartilhado, e cada teste devolve as linhas deles ao estado inicial.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties = [
        PSP_HOMOLOGATION,
        ACQUIRER_HOMOLOGATION,
        ACQUIRER_PRODUCTION,
        ACQUIRER_READ_TIMEOUT,
        FakePspIntegrationTest.ALLOW_FAKE,
    ],
)
@ExtendWith(OutputCaptureExtension::class)
class PaymentProviderSettingsApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val connections: PaymentProviderConnectionSource,
) {
    private val clientId = "client-id-Marcador-4821"
    private val secret = "s3cr3t-do-PSP-Marcador-9917"

    private val fullBody =
        mapOf(
            "environment" to "HOMOLOGATION",
            "clientId" to clientId,
            "clientSecret" to secret,
            "enabled" to true,
        )

    private fun path(code: Any) = "/api/v1/payment-providers/$code/settings"

    private fun clearPath(code: Any) = "${path(code)}/clear-credentials"

    @BeforeEach
    @AfterEach
    fun resetRows() {
        jdbc
            .sql(
                "UPDATE payments.provider_settings SET environment = 'HOMOLOGATION', client_id = NULL, " +
                    "client_secret = NULL, enabled = FALSE WHERE code IN ('TEST_PSP', 'TEST_ACQUIRER')",
            ).update()
    }

    @Test
    fun `the initial row reads as homologation, off, with no client id and no secret`(): Unit =
        with(iam) {
            val response = call(GET, path(TEST_PSP), asAdmin())

            val body = response.ok()
            body["environment"].asString() shouldBe "HOMOLOGATION"
            body["clientId"].isNull shouldBe true
            body["secretSet"].asBoolean() shouldBe false
            body["enabled"].asBoolean() shouldBe false
            response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
        }

    @Test
    fun `a full PUT is read back with the client id and the secret flag, and both are encrypted at rest`(): Unit =
        with(iam) {
            val etag = etagOf(TEST_PSP)

            val put = call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = etag)

            val written = put.ok()
            val newEtag = put.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
            newEtag shouldNotBe etag
            val read = call(GET, path(TEST_PSP), asAdmin())
            val body = read.ok()
            read.getHeader(HttpHeaders.ETAG) shouldBe newEtag
            for (view in listOf(written, body)) {
                view["environment"].asString() shouldBe "HOMOLOGATION"
                view["clientId"].asString() shouldBe clientId
                view["secretSet"].asBoolean() shouldBe true
                view["enabled"].asBoolean() shouldBe true
                view.has("clientSecret") shouldBe false
            }
            for (text in listOf(put, read).map { it.getContentAsString(Charsets.UTF_8) }) text shouldNotContain secret
            val (storedId, storedSecret) = storedCredential(TEST_PSP)
            for (stored in listOf(storedId.shouldNotBeNull(), storedSecret.shouldNotBeNull())) {
                stored shouldStartWith "v1:"
                stored shouldNotContain clientId
                stored shouldNotContain secret
            }
        }

    @Test
    fun `a PUT without secret in the same environment keeps the secret`(): Unit =
        with(iam) {
            val first = call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = etagOf(TEST_PSP))
            first.ok()

            val second =
                call(
                    PUT,
                    path(TEST_PSP),
                    asAdmin(),
                    (fullBody - "clientSecret") + ("clientId" to "outro-client"),
                    ifMatch = first.getHeader(HttpHeaders.ETAG),
                )

            val body = second.ok()
            body["secretSet"].asBoolean() shouldBe true
            body["clientId"].asString() shouldBe "outro-client"
            body["enabled"].asBoolean() shouldBe true
        }

    @Test
    fun `enabling without client id or secret is refused with 422 and nothing changes`(): Unit =
        with(iam) {
            val etag = etagOf(TEST_PSP)

            call(
                PUT,
                path(TEST_PSP),
                asAdmin(),
                mapOf("environment" to "HOMOLOGATION", "clientId" to clientId, "enabled" to true),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_SETTINGS_INCOMPLETE")
            call(
                PUT,
                path(TEST_PSP),
                asAdmin(),
                mapOf("environment" to "HOMOLOGATION", "clientSecret" to secret, "enabled" to true),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_SETTINGS_INCOMPLETE")

            etagOf(TEST_PSP) shouldBe etag
        }

    @Test
    fun `changing the environment without a new secret is refused with 422, with one it passes`(): Unit =
        with(iam) {
            val first = call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody, ifMatch = etagOf(TEST_ACQUIRER))
            first.ok()
            val etag = first.getHeader(HttpHeaders.ETAG)

            call(
                PUT,
                path(TEST_ACQUIRER),
                asAdmin(),
                (fullBody - "clientSecret") + ("environment" to "PRODUCTION"),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_SECRET_REQUIRED_FOR_ENVIRONMENT_CHANGE")

            call(
                PUT,
                path(TEST_ACQUIRER),
                asAdmin(),
                fullBody + ("environment" to "PRODUCTION") + ("clientSecret" to "segredo-de-producao"),
                ifMatch = etag,
            ).ok()["environment"]
                .asString() shouldBe "PRODUCTION"
        }

    @Test
    fun `an adapter that does not allow production refuses it with 422, even with a new secret`(): Unit =
        with(iam) {
            val etag = etagOf(TEST_PSP)

            call(
                PUT,
                path(TEST_PSP),
                asAdmin(),
                fullBody + ("environment" to "PRODUCTION"),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED")

            etagOf(TEST_PSP) shouldBe etag
            call(GET, path(TEST_PSP), asAdmin()).ok()["environment"].asString() shouldBe "HOMOLOGATION"
        }

    @Test
    fun `with the lock on, the FAKE_PSP has a settings row and refuses production with 422`(): Unit =
        with(iam) {
            val fake = FakePspIntegrationTest.FAKE_PSP
            val etag = etagOf(fake)

            call(
                PUT,
                path(fake),
                asAdmin(),
                fullBody + ("environment" to "PRODUCTION"),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED")

            etagOf(fake) shouldBe etag
            call(GET, path(fake), asAdmin()).ok()["environment"].asString() shouldBe "HOMOLOGATION"
        }

    @Test
    fun `a PUT or a clear without If-Match is 428 and with a stale one is 412`(): Unit =
        with(iam) {
            call(PUT, path(TEST_PSP), asAdmin(), fullBody).problem(428, "PRECONDITION_REQUIRED")
            call(POST, clearPath(TEST_PSP), asAdmin()).problem(428, "PRECONDITION_REQUIRED")
            call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = "\"999999\"").problem(412, "PRECONDITION_FAILED")
            call(POST, clearPath(TEST_PSP), asAdmin(), ifMatch = "\"999999\"").problem(412, "PRECONDITION_FAILED")
            val etag = etagOf(TEST_PSP)
            call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = etag).ok()

            call(PUT, path(TEST_PSP), asAdmin(), fullBody + ("clientId" to "outro"), ifMatch = etag)
                .problem(412, "PRECONDITION_FAILED")
            call(POST, clearPath(TEST_PSP), asAdmin(), ifMatch = etag).problem(412, "PRECONDITION_FAILED")
        }

    @Test
    fun `clearing erases the credential, turns off and keeps the environment, and a repeat changes nothing`(): Unit =
        with(iam) {
            val production = fullBody + ("environment" to "PRODUCTION")
            val configured = call(PUT, path(TEST_ACQUIRER), asAdmin(), production, ifMatch = etagOf(TEST_ACQUIRER))
            configured.ok()
            val trailBefore = auditEntries("payments.provider-settings.clear-credentials").size

            val cleared =
                call(POST, clearPath(TEST_ACQUIRER), asAdmin(), ifMatch = configured.getHeader(HttpHeaders.ETAG))

            val body = cleared.ok()
            body["environment"].asString() shouldBe "PRODUCTION"
            body["clientId"].isNull shouldBe true
            body["secretSet"].asBoolean() shouldBe false
            body["enabled"].asBoolean() shouldBe false
            storedCredential(TEST_ACQUIRER) shouldBe (null to null)
            val etag = cleared.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
            etag shouldNotBe configured.getHeader(HttpHeaders.ETAG)
            auditEntries("payments.provider-settings.clear-credentials").size shouldBe trailBefore + 1

            val again = call(POST, clearPath(TEST_ACQUIRER), asAdmin(), ifMatch = etag)

            again.ok()["enabled"].asBoolean() shouldBe false
            again.getHeader(HttpHeaders.ETAG) shouldBe etag
            auditEntries("payments.provider-settings.clear-credentials").size shouldBe trailBefore + 1
            // Religar exige a credencial inteira de novo.
            call(
                PUT,
                path(TEST_ACQUIRER),
                asAdmin(),
                mapOf("environment" to "PRODUCTION", "enabled" to true),
                ifMatch = etag,
            ).problem(422, "PAYMENT_PROVIDER_SETTINGS_INCOMPLETE")
        }

    @Test
    fun `an unknown code and MANUAL are 404, a code out of the pattern is 400`(): Unit =
        with(iam) {
            for (code in listOf("NO_SUCH_PSP", "MANUAL")) {
                call(GET, path(code), asAdmin()).problem(404, "PAYMENT_PROVIDER_NOT_FOUND")
                call(PUT, path(code), asAdmin(), fullBody, ifMatch = "\"0\"").problem(404, "PAYMENT_PROVIDER_NOT_FOUND")
                call(POST, clearPath(code), asAdmin(), ifMatch = "\"0\"").problem(404, "PAYMENT_PROVIDER_NOT_FOUND")
            }
            for (code in listOf("test_psp", "1PSP", "A".repeat(31), "TEST-PSP")) {
                val problem = call(GET, path(code), asAdmin()).problem(400, "VALIDATION_FAILED")
                problem["errors"].values().map { it["field"].asString() } shouldContainExactly listOf("code")
            }
        }

    @Test
    fun `without payments settings manage the request is 403, and the permission is not sensitive`(): Unit =
        with(iam) {
            val other = iam.createUserWith(TestGrant(definition(PaymentsPermissions.INTEGRATION_MANAGE), ALL))
            val etag = etagOf(TEST_PSP)

            call(GET, path(TEST_PSP), asTestUser(other)).problem(403, "PERMISSION_DENIED")
            call(PUT, path(TEST_PSP), asTestUser(other), fullBody, ifMatch = etag).problem(403, "PERMISSION_DENIED")
            call(POST, clearPath(TEST_PSP), asTestUser(other), ifMatch = etag).problem(403, "PERMISSION_DENIED")
            // A autorização vem antes da busca: o código desconhecido também é 403, sem revelar o que existe.
            call(GET, path("NO_SUCH_PSP"), asTestUser(other)).problem(403, "PERMISSION_DENIED")
            etagOf(TEST_PSP) shouldBe etag
            mockMvc
                .get(path(TEST_PSP))
                .andReturn()
                .response.status shouldBe 401

            val manager = iam.createUserWith(TestGrant(definition(PaymentsPermissions.SETTINGS_MANAGE), ALL))
            call(
                PUT,
                path(TEST_PSP),
                asTestUser(manager),
                fullBody,
                ifMatch = etag,
            ).ok()["secretSet"].asBoolean() shouldBe
                true

            val settings = definition(PaymentsPermissions.SETTINGS_MANAGE)
            settings.code.value shouldBe "payments.settings.manage"
            settings.sensitive shouldBe false
            settings.templates.shouldBeEmpty()
            val integration = definition(PaymentsPermissions.INTEGRATION_MANAGE)
            integration.code.value shouldBe "payments.integration.manage"
            integration.sensitive shouldBe false
            integration.templates shouldBe
                mapOf(RoleTemplate.MANAGER to TemplateGrant(ALL), RoleTemplate.FINANCE to TemplateGrant(ALL))
            settings.limits.shouldBeEmpty()
        }

    @Test
    fun `the trail of the PUT and of the clear carries neither the secret nor the client id`(): Unit =
        with(iam) {
            val first = call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = etagOf(TEST_PSP))
            first.ok()
            // Só o segredo muda: ainda assim há uma entrada.
            val second =
                call(
                    PUT,
                    path(TEST_PSP),
                    asAdmin(),
                    fullBody + ("clientSecret" to "outro-segredo-Marcador-31"),
                    ifMatch = first.getHeader(HttpHeaders.ETAG),
                )
            second.ok()
            call(POST, clearPath(TEST_PSP), asAdmin(), ifMatch = second.getHeader(HttpHeaders.ETAG)).ok()

            val updates = auditEntries("payments.provider-settings.update").take(2)
            val clear = auditEntries("payments.provider-settings.clear-credentials").first()

            for (entry in updates + clear) {
                entry.entityId shouldBe "TEST_PSP"
                entry.userId shouldBe adminId()
                val text = entry.before.orEmpty() + entry.after.shouldNotBeNull()
                text shouldNotContain secret
                text shouldNotContain "outro-segredo-Marcador-31"
                text shouldNotContain clientId
                text shouldContain "secretSet"
                text shouldContain "clientIdSet"
                entry.before.shouldNotBeNull() shouldNotBe entry.after
            }
        }

    @Test
    fun `no request, accepted or refused, writes the secret or the client id to the logs`(
        output: CapturedOutput,
    ): Unit =
        with(iam) {
            val logStart = output.all.length
            val first = call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody, ifMatch = etagOf(TEST_ACQUIRER))
            first.ok()
            val etag = first.getHeader(HttpHeaders.ETAG)
            call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody + ("enabled" to "talvez"), ifMatch = etag)
                .status shouldBe 400
            call(PUT, path(TEST_PSP), asAdmin(), fullBody + ("environment" to "PRODUCTION"), ifMatch = etagOf(TEST_PSP))
                .status shouldBe 422
            call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody, ifMatch = "\"0\"").status shouldBe 412
            call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody + ("clientSecret" to "  "), ifMatch = etag)
                .status shouldBe 400
            call(POST, clearPath(TEST_ACQUIRER), asAdmin(), ifMatch = etag).ok()
            connections.current(TEST_ACQUIRER).toString()

            val logs = output.all.substring(logStart)
            logs shouldNotContain secret
            logs shouldNotContain clientId
        }

    @Test
    fun `the connection is null while off or without credential and is reread after each PUT`(): Unit =
        with(iam) {
            connections.current(TEST_ACQUIRER).shouldBeNull()
            val off =
                call(
                    PUT,
                    path(TEST_ACQUIRER),
                    asAdmin(),
                    fullBody + ("enabled" to false),
                    ifMatch = etagOf(TEST_ACQUIRER),
                )
            off.ok()
            connections.current(TEST_ACQUIRER).shouldBeNull()

            val on = call(PUT, path(TEST_ACQUIRER), asAdmin(), fullBody, ifMatch = off.getHeader(HttpHeaders.ETAG))
            on.ok()

            val homologation = connections.current(TEST_ACQUIRER).shouldNotBeNull()
            homologation.environment shouldBe PaymentProviderEnvironment.HOMOLOGATION
            homologation.baseUrl shouldBe URI.create(ACQUIRER_HOMOLOGATION_URL)
            homologation.clientId shouldBe clientId
            homologation.clientSecret shouldBe secret
            homologation.connectTimeout shouldBe Duration.ofSeconds(5)
            homologation.readTimeout shouldBe Duration.ofSeconds(7)
            homologation.toString() shouldNotContain secret
            homologation.toString() shouldNotContain clientId
            val psp = call(PUT, path(TEST_PSP), asAdmin(), fullBody, ifMatch = etagOf(TEST_PSP))
            psp.ok()
            connections.current(TEST_PSP).shouldNotBeNull().let {
                it.baseUrl shouldBe URI.create(PSP_HOMOLOGATION_URL)
                it.readTimeout shouldBe Duration.ofSeconds(20)
            }

            val moved =
                call(
                    PUT,
                    path(TEST_ACQUIRER),
                    asAdmin(),
                    fullBody + ("environment" to "PRODUCTION") + ("clientSecret" to "segredo-novo"),
                    ifMatch = on.getHeader(HttpHeaders.ETAG),
                )
            moved.ok()

            val production = connections.current(TEST_ACQUIRER).shouldNotBeNull()
            production.environment shouldBe PaymentProviderEnvironment.PRODUCTION
            production.baseUrl shouldBe URI.create(ACQUIRER_PRODUCTION_URL)
            production.clientSecret shouldBe "segredo-novo"

            call(POST, clearPath(TEST_ACQUIRER), asAdmin(), ifMatch = moved.getHeader(HttpHeaders.ETAG)).ok()
            connections.current(TEST_ACQUIRER).shouldBeNull()
            connections.current(PaymentProviderCode.MANUAL).shouldBeNull()
            connections.current(PaymentProviderCode("NO_SUCH_PSP")).shouldBeNull()
        }

    private data class AuditRow(
        val entityId: String,
        val userId: UUID?,
        val before: String?,
        val after: String?,
    )

    /** As entradas da ação, da mais nova para a mais velha. */
    private fun auditEntries(action: String): List<AuditRow> =
        jdbc
            .sql(
                "SELECT entity_id, user_id, CAST(before_state AS text) AS b, CAST(after_state AS text) AS a " +
                    "FROM audit.audit_entry WHERE action = :action AND entity_id IN ('TEST_PSP', 'TEST_ACQUIRER') " +
                    "ORDER BY occurred_at DESC, id DESC",
            ).param("action", action)
            .query { rs, _ ->
                AuditRow(
                    rs.getString("entity_id"),
                    rs.getObject("user_id", UUID::class.java),
                    rs.getString("b"),
                    rs.getString("a"),
                )
            }.list()

    private fun storedCredential(code: PaymentProviderCode): Pair<String?, String?> =
        jdbc
            .sql("SELECT client_id, client_secret FROM payments.provider_settings WHERE code = :code")
            .param("code", code.value)
            .query { rs, _ -> rs.getString("client_id") to rs.getString("client_secret") }
            .single()

    private fun IamTestSupport.etagOf(code: PaymentProviderCode): String {
        val response = call(GET, path(code), asAdmin())
        response.status shouldBe 200
        return response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
    }

    private fun definition(code: com.zeny.hotel.shared.PermissionCode) =
        PaymentsPermissions.permissions.single { it.code == code }
}
