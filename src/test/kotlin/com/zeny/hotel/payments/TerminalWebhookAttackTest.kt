package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.order
import com.zeny.hotel.payments.TerminalCheckTestSupport.Companion.payment
import com.zeny.hotel.payments.application.TerminalCheckOutcome
import com.zeny.hotel.payments.application.TerminalHoldReason
import com.zeny.hotel.payments.application.TerminalOperationChecks
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClock
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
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
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Executor

/**
 * O webhook do terminal sob ataque (Review Focus 2 e 3 da E22 do M7): sem `Authorization`, com segredo errado,
 * anterior à troca, sem o prefixo ou com um JWT de usuário, `401`; com o segredo de outro provedor, `403`; em todos,
 * nenhuma consulta ao provedor, nada marcado e nenhuma trilha. Corpo malformado, `data.id` que não é texto ou fora do
 * padrão, `400` sem eco; acima de 16 KiB, `413`; id fora do formato de order, desconhecido, de outro provedor ou de
 * intenção segura, `204` sem consulta.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties = [CARD_PROVIDER_FAKE_PSP, SMART_POS_TERMINALS, SMART_POS_SECOND_TERMINAL, FAKE_PSP_SHORT_READ_TIMEOUT],
)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LongParameterList") // os beans do ataque e do apoio
class TerminalWebhookAttackTest(
    @Autowired payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
    @Autowired private val checks: TerminalOperationChecks,
    @Autowired clock: MutableClock,
) : FakePspIntegrationTest() {
    @Suppress("VarCouldBeVal", "UnusedPrivateProperty") // o Spring troca o bean; o campo só declara a troca
    @TestBean(name = SynchronousPixChecks.BEAN, methodName = SynchronousPixChecks.FACTORY)
    private lateinit var checksExecutor: Executor

    private val support = TerminalCheckTestSupport(payments, jdbc, clock)
    private lateinit var secret: String
    private lateinit var sent: TerminalCheckTestSupport.Sent

    @BeforeEach
    fun setUp() {
        FakePspTestServer.reset()
        FakePspServed.clear()
        iam.enableFakePsp()
        secret = iam.generateWebhookSecret(FAKE_PSP)
        sent = support.sent()
        // Uma consulta, se acontecesse, confirmaria a operação: nenhuma pode acontecer.
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "processed", payment()))
        FakePspTestServer.server.resetRequests()
    }

    @AfterEach
    fun tearDown() {
        jdbc.resetFakePspSettings()
        jdbc.resetWebhookSecrets()
        FakePspTestServer.reset()
    }

    @Test
    fun `no authorization, a wrong, unprefixed, previous or user token is 401 with no query and nothing marked`() {
        val previous = secret
        val current = iam.generateWebhookSecret(FAKE_PSP)
        val trailBefore = trailSize()
        val body = terminalWebhookBody(sent.orderId)

        assertSoftly {
            listOf(
                "sem Authorization" to null,
                "segredo errado" to "zpw_" + "A".repeat(SECRET_LENGTH),
                "sem o prefixo" to current.removePrefix("zpw_"),
                "anterior à troca" to previous,
                "JWT de usuário" to "eyJhbGciOiJSUzI1NiJ9.e30.c2lnbmF0dXJh",
            ).forEach { (name, token) ->
                withClue(name) {
                    mockMvc.terminalWebhook(FAKE_PSP, token, body).problemCode(UNAUTHORIZED) shouldBe "UNAUTHENTICATED"
                }
            }
        }

        nothingHappened(trailBefore)
    }

    @Test
    fun `the secret of another provider is 403 with no query and nothing marked`() {
        val other = iam.generateWebhookSecret(TEST_PSP)
        val trailBefore = trailSize()
        val body = terminalWebhookBody(sent.orderId)

        mockMvc.terminalWebhook(FAKE_PSP, other, body).problemCode(FORBIDDEN) shouldBe "ACCESS_DENIED"
        mockMvc.terminalWebhook(TEST_PSP, secret, body).problemCode(FORBIDDEN) shouldBe "ACCESS_DENIED"

        nothingHappened(trailBefore)
    }

    @Test
    fun `a hostile body is 400 without echo, and one above 16 KiB is 413`(output: CapturedOutput) {
        val logStart = output.all.length
        val marker = "Marcador7731Hostil"
        val trailBefore = trailSize()
        val cases =
            listOf(
                "malformado" to """{"data":{"id":"$marker""",
                "id numérico" to """{"data":{"id":123456789012345678901234567890}}""",
                "id booleano" to """{"data":{"id":true}}""",
                "id objeto" to """{"data":{"id":{"x":"$marker"}}}""",
                "id lista" to """{"data":{"id":["$marker"]}}""",
                "data texto" to """{"data":"$marker"}""",
                "data número" to """{"data":7}""",
                "data lista" to """{"data":[{"id":"${sent.orderId}"}]}""",
                "id acima de 40" to terminalWebhookBody(marker + "A".repeat(SECRET_LENGTH)),
                "id com símbolo" to terminalWebhookBody("${marker}ORD<script>"),
                "id com hífen" to terminalWebhookBody("$marker-1"),
                "id vazio" to terminalWebhookBody(""),
                "corpo vazio" to "",
                "corpo lista" to "[]",
            )

        assertSoftly {
            cases.forEach { (name, body) ->
                withClue(name) {
                    val response = mockMvc.terminalWebhook(FAKE_PSP, secret, body)
                    response.status shouldBe BAD_REQUEST
                    response.getContentAsString(Charsets.UTF_8) shouldNotContain marker
                }
            }
            withClue("acima de 16 KiB") {
                val padding = "a".repeat(MAX_BODY_BYTES)
                val response =
                    mockMvc.terminalWebhook(FAKE_PSP, secret, """{"data":{"id":"${sent.orderId}"},"x":"$padding"}""")
                response.problemCode(PAYLOAD_TOO_LARGE) shouldBe "PAYLOAD_TOO_LARGE"
            }
        }

        nothingHappened(trailBefore)
        val logs = output.all.substring(logStart)
        logs shouldNotContain marker
        logs shouldNotContain secret
    }

    @Test
    fun `a body of exactly 16 KiB is read`() {
        val prefix = """{"data":{"id":"${sent.orderId}"},"x":""""
        val body = prefix + "a".repeat(MAX_BODY_BYTES - prefix.length - 2) + "\"}"
        body.toByteArray().size shouldBe MAX_BODY_BYTES

        mockMvc.terminalWebhook(FAKE_PSP, secret, body).status shouldBe NO_CONTENT

        support.queries(sent.orderId) shouldBe 1
    }

    @Test
    fun `an id outside the order format, an unknown order or one of another provider is 204 with no query`() {
        val otherProviderSecret = iam.generateWebhookSecret(TEST_PSP)
        val trailBefore = trailSize()
        val unknown = TerminalCheckTestSupport.newOrderId()

        listOf(
            "txid de Pix" to "a".repeat(TXID_LENGTH),
            "minúsculas" to sent.orderId.lowercase(),
            "sem o prefixo ORD" to sent.orderId.removePrefix("ORD"),
            "order acima de 35" to sent.orderId + "A".repeat(FILLER),
            "order desconhecida" to unknown,
        ).forEach { (name, id) ->
            withClue(name) {
                mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(id)).status shouldBe NO_CONTENT
            }
        }
        // O id de uma operação do FAKE_PSP avisado pelo outro provedor, com o segredo dele: nada casa.
        mockMvc
            .terminalWebhook(TEST_PSP, otherProviderSecret, terminalWebhookBody(sent.orderId))
            .status shouldBe NO_CONTENT

        nothingHappened(trailBefore)
        support.queries(unknown) shouldBe 0
    }

    @Test
    fun `a notice of a held intent is 204 with no query and nothing marked`() {
        support.stubOrder(sent.orderId, order(sent.orderId, sent.reference, "at_terminal", amount = "51.00"))
        checks.check(sent.intentId) shouldBe TerminalCheckOutcome.Held(TerminalHoldReason.MISMATCH)
        FakePspTestServer.server.resetRequests()
        val trailBefore = trailSize()

        mockMvc.terminalWebhook(FAKE_PSP, secret, terminalWebhookBody(sent.orderId)).status shouldBe NO_CONTENT

        FakePspTestServer.server.allServeEvents.size shouldBe 0
        trailSize() shouldBe trailBefore
        support.row(sent.intentId).requestedAt shouldBe null
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
    }

    /** Nenhuma consulta ao provedor, nenhuma trilha, nada marcado e a operação ainda pendente. */
    private fun nothingHappened(trailBefore: Long) {
        FakePspTestServer.server.allServeEvents.size shouldBe 0
        trailSize() shouldBe trailBefore
        support.row(sent.intentId).requestedAt shouldBe null
        support.intent(sent.intentId).status shouldBe PaymentIntentStatus.PENDING
    }

    private fun MockHttpServletResponse.problemCode(expected: Int): String {
        withClue(getContentAsString(Charsets.UTF_8)) {
            status shouldBe expected
            MediaType.parseMediaType(contentType!!).isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) shouldBe true
        }
        return jsonMapper.readTree(getContentAsString(Charsets.UTF_8))["code"].asString()
    }

    private fun trailSize(): Long = jdbc.sql("SELECT count(*) FROM audit.audit_entry").query(Long::class.java).single()

    private companion object {
        const val NO_CONTENT = 204
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val PAYLOAD_TOO_LARGE = 413
        const val MAX_BODY_BYTES = 16 * 1024
        const val SECRET_LENGTH = 43
        const val TXID_LENGTH = 32
        const val FILLER = 15
    }
}
