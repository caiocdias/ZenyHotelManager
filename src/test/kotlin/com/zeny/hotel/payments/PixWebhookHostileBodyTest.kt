package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.MutableClockConfiguration
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldNotBeNull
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
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.util.concurrent.Executor

/**
 * O parsing hostil do corpo do webhook Pix (Riscos e Review Focus 3 da E02 do M7, redespacho do testador): `pix` com
 * tipo errado, `txid` numérico ou booleano, Unicode e controle no `txid`, JSON profundamente aninhado, corpo vazio e
 * `Content-Type` errado são recusados (`400` ou `415`) sem eco do corpo na resposta nem no log, sem consulta ao
 * provedor, sem trilha e sem marcar o aviso; o lote válido com campos extras grandes dentro de 16 KiB segue `204`.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, MutableClockConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = ["zeny.payments.pix-provider=FAKE_PSP"])
@ExtendWith(OutputCaptureExtension::class)
class PixWebhookHostileBodyTest(
    @Autowired private val payments: PaymentsApi,
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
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
        // Uma consulta, se acontecesse, confirmaria a cobrança: nenhuma pode acontecer nos corpos recusados.
        val payment = FakePspTestServer.payment(PaymentIntentFixtures.endToEndId(), charge.txid, AMOUNT)
        FakePspServed.stub(
            "GET",
            chargePath(charge.txid),
            OK,
            FakePspTestServer.charge(charge.txid, "CONCLUIDA", AMOUNT, "[$payment]"),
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
    fun `a pix field of the wrong type is 400 without echo, query, trail or notice`(output: CapturedOutput) {
        refused(
            output,
            listOf(
                "pix objeto" to """{"pix":{"txid":"${charge.txid}","m":"$MARKER"}}""",
                "pix string" to """{"pix":"$MARKER${charge.txid}"}""",
                "pix número" to """{"pix":42,"m":"$MARKER"}""",
                "pix nulo" to """{"pix":null,"m":"$MARKER"}""",
                "item string" to """{"pix":["$MARKER${charge.txid}"]}""",
                "item lista" to """{"pix":[["$MARKER"]]}""",
                "txid objeto" to """{"pix":[{"txid":{"v":"$MARKER"}}]}""",
                "txid lista" to """{"pix":[{"txid":["${charge.txid}","$MARKER"]}]}""",
                "raiz lista" to """[{"txid":"${charge.txid}","m":"$MARKER"}]""",
            ),
        )
    }

    @Test
    fun `a numeric or boolean txid is 400, never coerced to the charge txid`(output: CapturedOutput) {
        // Um txid de cobrança só com dígitos, que um conversor permissivo transformaria na string da cobrança.
        val digits = "1".repeat(TXID_LENGTH)
        refused(
            output,
            listOf(
                "txid número" to """{"pix":[{"txid":$digits,"m":"$MARKER"}]}""",
                "txid booleano" to """{"pix":[{"txid":true,"m":"$MARKER"}]}""",
                "txid decimal" to """{"pix":[{"txid":1.5,"m":"$MARKER"}]}""",
            ),
        )
    }

    @Test
    fun `unicode and control characters in the txid are 400 without echo`(output: CapturedOutput) {
        val base = charge.txid.dropLast(1)
        refused(
            output,
            listOf(
                "NUL" to """{"pix":[{"txid":"$base\u0000","m":"$MARKER"}]}""",
                "quebra de linha" to """{"pix":[{"txid":"$base\n","m":"$MARKER"}]}""",
                "tabulação" to """{"pix":[{"txid":"$base\t","m":"$MARKER"}]}""",
                "dígito arábico" to """{"pix":[{"txid":"${base}٣","m":"$MARKER"}]}""",
                "letra larga" to """{"pix":[{"txid":"${base}ａ","m":"$MARKER"}]}""",
                "letra acentuada" to """{"pix":[{"txid":"${base}é","m":"$MARKER"}]}""",
                "espaço" to """{"pix":[{"txid":"$base ","m":"$MARKER"}]}""",
                "escape cru" to "{\"pix\":[{\"txid\":\"$base\u0001\",\"m\":\"$MARKER\"}]}",
            ),
        )
    }

    @Test
    fun `a deeply nested body within 16 KiB is 400 without a server error`(output: CapturedOutput) {
        val depth = NESTING
        val nested = "[".repeat(depth) + "\"$MARKER\"" + "]".repeat(depth)
        val body = """{"pix":[{"txid":"${charge.txid}"}],"x":$nested}"""
        withClue(body.length) { (body.toByteArray().size <= MAX_BODY_BYTES) shouldBe true }

        refused(output, listOf("aninhado" to body))
    }

    @Test
    fun `an empty body is 400`(output: CapturedOutput) {
        refused(output, listOf("vazio" to "", "espaços" to "   ", "só nulo" to "null"))
    }

    @Test
    fun `a wrong or missing content type is 415 without echo, query or notice`(output: CapturedOutput) {
        val logStart = output.all.length
        val trailBefore = trailSize()
        val body = """{"pix":[{"txid":"${charge.txid}","m":"$MARKER"}]}"""

        assertSoftly {
            listOf(MediaType.TEXT_PLAIN, MediaType.APPLICATION_FORM_URLENCODED, MediaType.APPLICATION_XML, null)
                .forEach { type ->
                    withClue(type) {
                        val response = post(type, body)
                        response.status shouldBe UNSUPPORTED_MEDIA_TYPE
                        response.getContentAsString(Charsets.UTF_8) shouldNotContain MARKER
                    }
                }
        }

        nothingHappened(trailBefore)
        output.all.substring(logStart) shouldNotContain MARKER
    }

    @Test
    fun `a valid lot with large extra fields within 16 KiB is 204 and checks the charge once`(output: CapturedOutput) {
        val logStart = output.all.length
        val prefix = """{"pix":[{"txid":"${charge.txid}","infoPagador":""""
        val suffix = """","extra":{"a":[1,2,3],"b":null}}],"outro":{"campo":"$MARKER"}}"""
        val filler = "z".repeat(MAX_BODY_BYTES - prefix.length - suffix.length - MARKER.length) + MARKER
        val body = prefix + filler + suffix
        body.toByteArray().size shouldBe MAX_BODY_BYTES

        val response = post(MediaType.APPLICATION_JSON, body)

        withClue(response.getContentAsString(Charsets.UTF_8)) { response.status shouldBe NO_CONTENT }
        FakePspServed.count("GET", chargePath(charge.txid)) shouldBe 1
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.SUCCEEDED
        val logs = output.all.substring(logStart)
        logs shouldNotContain MARKER
        // A consulta que confirmou trouxe o copia-e-cola do provedor: ele não vai ao log nem à trilha.
        logs shouldNotContain PROVIDER_COPY
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE CAST(before_state AS text) LIKE :copy " +
                    "OR CAST(after_state AS text) LIKE :copy",
            ).param("copy", "%$PROVIDER_COPY%")
            .query(Long::class.java)
            .single() shouldBe 0
    }

    /** Cada corpo de [cases] é recusado com `400` sem eco; no fim, nada consultado, gravado ou logado com o corpo. */
    private fun refused(
        output: CapturedOutput,
        cases: List<Pair<String, String>>,
    ) {
        val logStart = output.all.length
        val trailBefore = trailSize()

        assertSoftly {
            cases.forEach { (name, body) ->
                withClue(name) {
                    val response = post(MediaType.APPLICATION_JSON, body)
                    val content = response.getContentAsString(Charsets.UTF_8)
                    withClue(content) {
                        response.status shouldBe BAD_REQUEST
                        problemCode(content) shouldBeIn listOf("MALFORMED_REQUEST", "VALIDATION_FAILED")
                    }
                    content shouldNotContain MARKER
                    content shouldNotContain charge.txid
                }
            }
        }

        nothingHappened(trailBefore)
        val logs = output.all.substring(logStart)
        logs shouldNotContain MARKER
        logs shouldNotContain secret
    }

    private fun nothingHappened(trailBefore: Long) {
        FakePspServed.total() shouldBe 0
        trailSize() shouldBe trailBefore
        payments.pixCharge(charge.intentId).shouldNotBeNull().status shouldBe PaymentIntentStatus.PENDING
        noticePending() shouldBe false
    }

    private fun post(
        type: MediaType?,
        body: String,
    ): MockHttpServletResponse =
        mockMvc
            .post(pixWebhookPath(FAKE_PSP)) {
                header(HttpHeaders.AUTHORIZATION, "Bearer $secret")
                if (type != null) contentType = type
                content = body
            }.andReturn()
            .response

    private fun problemCode(content: String): String? = CODE.find(content)?.groupValues?.get(1)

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

    private fun trailSize(): Long = jdbc.sql("SELECT count(*) FROM audit.audit_entry").query(Long::class.java).single()

    private fun noticePending(): Boolean =
        jdbc
            .sql("SELECT requested_at IS NOT NULL FROM payments.pix_charge_check WHERE intent_id = :id")
            .param("id", charge.intentId.value)
            .query(Boolean::class.java)
            .single()

    private companion object {
        const val MARKER = "Hostil4417Marcador"

        /** O copia-e-cola que o `FakePspTestServer.charge` devolve na consulta. */
        const val PROVIDER_COPY = "00020126-copia-e-cola"
        const val AMOUNT = "150.00"
        const val OK = 200
        const val NO_CONTENT = 204
        const val BAD_REQUEST = 400
        const val UNSUPPORTED_MEDIA_TYPE = 415
        const val MAX_BODY_BYTES = 16 * 1024
        const val TXID_LENGTH = 32
        const val NESTING = 4000
        val CODE = Regex(""""code"\s*:\s*"([A-Z_]+)"""")

        fun chargePath(txid: String) = PixChargeTestFixtures.chargePath(txid)
    }
}
