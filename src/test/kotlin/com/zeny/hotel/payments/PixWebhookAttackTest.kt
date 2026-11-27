package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.ServiceCredentialRealm
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.server.PathContainer
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import org.springframework.web.util.pattern.PathPatternParser
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.Executor

/**
 * O webhook Pix sob ataque (Review Focus 2 e 3 da E02 do M7): sem `Authorization`, com segredo errado, anterior à
 * troca, sem o prefixo ou com um JWT de usuário, `401`; com o segredo de outro provedor, `403`; em todos, nenhuma
 * consulta ao provedor e nenhuma trilha. Corpo malformado, com 51 itens ou txid fora do padrão, `400` sem eco; acima
 * de 16 KiB, `413`; txid desconhecido, `204` sem consulta. O realm `payments-webhook` só cobre os controllers dos
 * webhooks (Pix e terminal), e o contrato leva o esquema `paymentsWebhookToken` só nas operações deles.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans do ataque e do apoio
class PixWebhookAttackTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired private val context: ApplicationContext,
    @Autowired @Qualifier("requestMappingHandlerMapping") private val handlerMapping: RequestMappingHandlerMapping,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var pixChecksExecutor: Executor

    private lateinit var secret: String
    private lateinit var charge: PixChargeView

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        charge = sentCharge()
        // Uma consulta, se acontecesse, confirmaria a cobrança: nenhuma pode acontecer.
        FakePspServed.stub(
            "GET",
            chargePath(charge.txid),
            OK,
            FakePspTestServer.charge(
                charge.txid,
                "CONCLUIDA",
                AMOUNT,
                "[${FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), charge.txid, AMOUNT)}]",
            ),
        )
        FakePspServed.clear()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `no authorization, a wrong, unprefixed, previous or user token is 401 with no query and no trail`() {
        val previous = secret
        val current = iam.generateWebhookSecret(FAKE_PSP)
        val trailBefore = trailSize()
        val body = pixWebhookBody(charge.txid)

        assertSoftly {
            listOf(
                "sem Authorization" to null,
                "segredo errado" to "zpw_" + "A".repeat(SECRET_LENGTH),
                "sem o prefixo" to current.removePrefix("zpw_"),
                "anterior à troca" to previous,
                "JWT de usuário" to "eyJhbGciOiJSUzI1NiJ9.e30.c2lnbmF0dXJh",
            ).forEach { (name, token) ->
                withClue(name) {
                    val response = mockMvc.pixWebhook(FAKE_PSP, token, body)
                    response.problemCode(UNAUTHORIZED) shouldBe "UNAUTHENTICATED"
                }
            }
        }

        FakePspServed.total() shouldBe 0
        trailSize() shouldBe trailBefore
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        noticePending() shouldBe false
    }

    @Test
    fun `the secret of another provider is 403 with no query and no trail`() {
        val other = iam.generateWebhookSecret(TEST_PSP)
        val trailBefore = trailSize()

        mockMvc.pixWebhook(FAKE_PSP, other, pixWebhookBody(charge.txid)).problemCode(FORBIDDEN) shouldBe
            "ACCESS_DENIED"
        mockMvc.pixWebhook(TEST_PSP, secret, pixWebhookBody(charge.txid)).problemCode(FORBIDDEN) shouldBe
            "ACCESS_DENIED"

        FakePspServed.total() shouldBe 0
        trailSize() shouldBe trailBefore
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        noticePending() shouldBe false
    }

    @Test
    fun `a hostile body is 400 without echo, and one above 16 KiB is 413`(output: CapturedOutput) {
        val logStart = output.all.length
        val marker = "Marcador7731Hostil"
        val trailBefore = trailSize()
        val cases =
            listOf(
                Triple("malformado", """{"pix":[{"txid":"$marker""", "MALFORMED_REQUEST"),
                Triple("51 itens", pixWebhookBody(*Array(MAX_ITEMS + 1) { charge.txid }), "VALIDATION_FAILED"),
                Triple("txid acima de 35", pixWebhookBody(marker + "a".repeat(SECRET_LENGTH)), "VALIDATION_FAILED"),
                Triple("txid com símbolo", pixWebhookBody("${marker}abcdefghij<script>"), "VALIDATION_FAILED"),
                Triple("txid com hífen", pixWebhookBody("$marker-1"), "VALIDATION_FAILED"),
                Triple("txid vazio", pixWebhookBody(""), "VALIDATION_FAILED"),
                Triple("sem pix", """{"outro":"$marker"}""", "VALIDATION_FAILED"),
                Triple("item nulo", """{"pix":[null]}""", "VALIDATION_FAILED"),
                Triple("item nulo com outro", """{"pix":[null,{"txid":"${charge.txid}"}]}""", "VALIDATION_FAILED"),
                Triple("pix nulo", """{"pix":null}""", "VALIDATION_FAILED"),
            )

        assertSoftly {
            cases.forEach { (name, body, code) ->
                withClue(name) {
                    val response = mockMvc.pixWebhook(FAKE_PSP, secret, body)
                    response.problemCode(BAD_REQUEST) shouldBe code
                    response.getContentAsString(Charsets.UTF_8) shouldNotContain marker
                }
            }
            withClue("acima de 16 KiB") {
                val padding = "a".repeat(MAX_BODY_BYTES)
                val response =
                    mockMvc.pixWebhook(FAKE_PSP, secret, """{"pix":[{"txid":"${charge.txid}"}],"x":"$padding"}""")
                response.problemCode(PAYLOAD_TOO_LARGE) shouldBe "PAYLOAD_TOO_LARGE"
            }
        }

        FakePspServed.total() shouldBe 0
        trailSize() shouldBe trailBefore
        noticePending() shouldBe false
        val logs = output.all.substring(logStart)
        logs shouldNotContain marker
        logs shouldNotContain secret
    }

    @Test
    fun `a body of exactly 16 KiB is read`() {
        val prefix = """{"pix":[{"txid":"${charge.txid}"}],"x":""""
        val body = prefix + "a".repeat(MAX_BODY_BYTES - prefix.length - 2) + "\"}"
        body.toByteArray().size shouldBe MAX_BODY_BYTES

        mockMvc.pixWebhook(FAKE_PSP, secret, body).status shouldBe NO_CONTENT

        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
    }

    @Test
    fun `an unknown txid, a body without items, an item without txid or a short txid is 204 with no query`() {
        val trailBefore = trailSize()

        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody("a".repeat(TXID_LENGTH))).status shouldBe NO_CONTENT
        mockMvc.pixWebhook(FAKE_PSP, secret, """{"pix":[]}""").status shouldBe NO_CONTENT
        // A API Pix do BCB: o txid do Pix recebido é opcional e vai de 1 a 35; fora do padrão de cobrança, é ignorado.
        mockMvc.pixWebhook(FAKE_PSP, secret, """{"pix":[{"endToEndId":"x"}]}""").status shouldBe NO_CONTENT
        mockMvc.pixWebhook(FAKE_PSP, secret, """{"pix":[{"txid":null}]}""").status shouldBe NO_CONTENT
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody("a")).status shouldBe NO_CONTENT
        mockMvc.pixWebhook(FAKE_PSP, secret, pixWebhookBody("a".repeat(TXID_MIN - 1))).status shouldBe NO_CONTENT

        FakePspServed.total() shouldBe 0
        trailSize() shouldBe trailBefore
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
    }

    @Test
    fun `items that are not charges are ignored and the charge in the same lot is still checked`() {
        val body =
            """{"pix":[{"endToEndId":"x"},{"txid":"curto123"},{"txid":"${charge.txid}"},""" +
                """{"txid":"${"b".repeat(TXID_MIN - 1)}"}]}"""

        mockMvc.pixWebhook(FAKE_PSP, secret, body).status shouldBe NO_CONTENT

        FakePspServed.total() shouldBe 1
        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.SUCCEEDED
    }

    @Test
    fun `only the webhook controller lives under the realm prefix and no other route matches it`() {
        val realm = context.getBeansOfType(ServiceCredentialRealm::class.java).values.single { it.name == REALM }
        realm.pathPrefix shouldBe "/api/v1/payments/webhooks/"
        realm.openApiScheme shouldBe SCHEME
        val mappings =
            handlerMapping.handlerMethods
                .filter { (_, handler) -> handler.beanType.packageName.startsWith("com.zeny.hotel") }
                .toList()
        val covered =
            mappings.filter { (info, _) ->
                info.pathPatternsCondition
                    ?.patternValues
                    .orEmpty()
                    .any { it.startsWith(realm.pathPrefix) }
            }
        covered.shouldNotBeEmpty()
        covered.forEach { (_, handler) ->
            handler.beanType.simpleName shouldBeIn setOf("PixWebhookController", "TerminalWebhookController")
        }
        val parser = PathPatternParser()
        val samples = listOf(realm.pathPrefix.trimEnd('/'), realm.pathPrefix + "x", realm.pathPrefix + "x/y")
        mappings.filterNot { it in covered }.forEach { (info, handler) ->
            info.pathPatternsCondition?.patternValues.orEmpty().forEach { pattern ->
                samples.forEach { sample ->
                    withClue("${handler.beanType.simpleName}: $pattern casa $sample") {
                        parser.parse(pattern).matches(PathContainer.parsePath(sample)) shouldBe false
                    }
                }
            }
        }
    }

    @Test
    fun `the contract has the webhook scheme only on the webhook operation`() {
        val doc =
            jsonMapper.readTree(
                mockMvc
                    .get("/v3/api-docs")
                    .andReturn()
                    .response.contentAsString,
            )

        doc["components"]["securitySchemes"][SCHEME]["scheme"].asString() shouldBe "bearer"
        doc["components"]["securitySchemes"][SCHEME]["bearerFormat"].asString() shouldBe "opaque"
        val withScheme =
            doc["paths"].properties().flatMap { (path, item) ->
                item.properties().mapNotNull { (method, operation) ->
                    val schemes = operation["security"]?.values()?.flatMap { it.propertyNames().toList() }
                    "$method $path".takeIf { SCHEME in schemes.orEmpty() }?.also { schemes shouldBe listOf(SCHEME) }
                }
            }
        withScheme shouldContainExactlyInAnyOrder
            listOf("post /api/v1/payments/webhooks/{code}/pix", "post /api/v1/payments/webhooks/{code}/terminal")
        doc["info"]["description"].asString().contains(SCHEME) shouldBe true
    }

    @Test
    fun `a request with the webhook secret outside the realm prefix is 401`() {
        mockMvc
            .post("/api/v1/payment-providers/FAKE_PSP/settings/webhook-secret") {
                header(HttpHeaders.AUTHORIZATION, "Bearer $secret")
                contentType = MediaType.APPLICATION_JSON
            }.andReturn()
            .response
            .problemCode(UNAUTHORIZED) shouldBe "UNAUTHENTICATED"
    }

    private fun sentCharge(): PixChargeView {
        val started =
            payments.startPixCharge(
                PixChargeRequest(
                    PaymentIntentFixtures.PURPOSE,
                    PaymentTarget("test.target", UuidV7.generate()),
                    Money.of(AMOUNT),
                    Duration.ofMinutes(30),
                ),
            )
        FakePspTestServer.stubCreateCharge(started.txid, AMOUNT)
        return payments.sendPixCharge(started.intentId).also {
            it.requestStatus shouldBe PixChargeRequestStatus.SENT
        }
    }

    private fun MockHttpServletResponse.problemCode(expected: Int): String {
        withClue(getContentAsString(Charsets.UTF_8)) {
            status shouldBe expected
            MediaType.parseMediaType(contentType!!).isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) shouldBe true
        }
        return jsonMapper.readTree(getContentAsString(Charsets.UTF_8))["code"].asString()
    }

    private fun trailSize(): Long = jdbc.sql("SELECT count(*) FROM audit.audit_entry").query(Long::class.java).single()

    /** Se a cadência da cobrança tem um aviso pendente. */
    private fun noticePending(): Boolean =
        jdbc
            .sql("SELECT requested_at IS NOT NULL FROM payments.pix_charge_check WHERE intent_id = :id")
            .param("id", charge.intentId.value)
            .query(Boolean::class.java)
            .single()

    private companion object {
        const val AMOUNT = "150.00"
        const val REALM = "payments-webhook"
        const val SCHEME = "paymentsWebhookToken"
        const val OK = 200
        const val NO_CONTENT = 204
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val PAYLOAD_TOO_LARGE = 413
        const val MAX_ITEMS = 50
        const val MAX_BODY_BYTES = 16 * 1024
        const val SECRET_LENGTH = 43
        const val TXID_LENGTH = 32
        const val TXID_MIN = 26

        fun chargePath(txid: String) = PaymentRequestSendFixtures.chargePath(txid)
    }
}
