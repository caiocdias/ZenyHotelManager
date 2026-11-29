package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.pixWebhook
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.logging.LogLevel
import org.springframework.boot.logging.LoggingSystem
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.HttpMethod.POST
import org.springframework.http.HttpMethod.PUT
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import io.kotest.matchers.collections.shouldContain as shouldContainItem

/**
 * A guarda de número de cartão nos corpos de request de conta e de pagamento (M7 E21, RNF-10, PCI): o PAN no texto
 * livre (motivo, NSU, autorização, credencial do provedor, `txid` do webhook), solto ou seguido de CVV, é `400
 * CARD_NUMBER_NOT_ACCEPTED`, sem eco do valor na resposta, sem nada gravado e sem o valor em claro no log (o DEBUG da
 * leitura do corpo, ligado aqui, registra o objeto lido: o valor sai mascarado).
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(
    properties = [
        FakePspIntegrationTest.ALLOW_FAKE,
    ],
)
@ExtendWith(OutputCaptureExtension::class)
@Suppress("LargeClass", "LongMethod", "LongParameterList") // uma recusa por tipo de request
class CardNumberGuardApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val loggingSystem: LoggingSystem,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val pan = "4111111111111111"
    private val grouped = "4111 1111 1111 1111"
    private val withCvv = "4111 1111 1111 1111 123"

    private val debugged = listOf("org.springframework.web.servlet.mvc.method.annotation")
    private val levels = mutableMapOf<String, LogLevel?>()

    /** O DEBUG da leitura do corpo só vale neste teste: o nível do log é global à JVM e não vaza para os outros. */
    @BeforeEach
    fun debugBodyReading() {
        debugged.forEach {
            levels[it] = loggingSystem.getLoggerConfiguration(it)?.configuredLevel
            loggingSystem.setLogLevel(it, LogLevel.DEBUG)
        }
    }

    @AfterEach
    fun resetSecretsAndLevels() {
        jdbc.resetWebhookSecrets()
        debugged.forEach { loggingSystem.setLogLevel(it, levels[it]) }
    }

    private fun id() = UuidV7.generate()

    private fun inDays(days: Long) = Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)

    /** Recusa a chamada com `400 CARD_NUMBER_NOT_ACCEPTED` no campo [field], sem o valor na resposta. */
    private fun refused(
        output: CapturedOutput,
        method: HttpMethod,
        path: String,
        body: Map<String, Any?>,
        field: String,
    ) = with(billing) {
        withClue("$method $path $body") {
            val response = call(method, path, admin, body)
            val problem = response.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            problem["errors"].toList().map { it["field"].asString() } shouldContainItem field
            val text = response.getContentAsString(Charsets.UTF_8)
            listOf(pan, grouped, "4111").forEach { text shouldNotContain it }
        }
        logged(output).let { log -> listOf(pan, grouped, withCvv).forEach { log shouldNotContain it } }
    }

    /**
     * As entradas da trilha (de qualquer teste: o banco é compartilhado) com o número do cartão em algum valor de texto
     * do retrato, antes ou depois, solto, agrupado ou seguido de CVV: os dígitos de cada valor, sem separadores, contêm
     * o PAN inteiro. Não busca um trecho curto como `4111`, que aparece por acaso num UUID (um `folioId`
     * `…-d4111502b41d` já fez o teste falhar sem vazamento nenhum).
     */
    private fun auditEntriesWithTheCardNumber(): Long =
        jdbc
            .sql(
                """
                SELECT count(*) FROM audit.audit_entry a
                WHERE EXISTS (
                    SELECT 1 FROM jsonb_path_query(COALESCE(a.after_state, '{}'::jsonb), 'strict $.**') v
                    WHERE jsonb_typeof(v) = 'string' AND regexp_replace(v #>> '{}', '[^0-9]', '', 'g') LIKE :digits
                ) OR EXISTS (
                    SELECT 1 FROM jsonb_path_query(COALESCE(a.before_state, '{}'::jsonb), 'strict $.**') v
                    WHERE jsonb_typeof(v) = 'string' AND regexp_replace(v #>> '{}', '[^0-9]', '', 'g') LIKE :digits
                )
                """.trimIndent(),
            ).param("digits", "%$pan%")
            .query(Long::class.java)
            .single()

    /** O log da aplicação, sem o eco do próprio MockMvc (`Body = ...`), que não é log do servidor. */
    private fun logged(output: CapturedOutput) =
        output.all
            .lines()
            .filterNot { it.trimStart().startsWith("Body =") }
            .joinToString("\n")

    @Test
    fun `a card number in the reason of a folio operation is refused and never stored nor logged`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = openFolio()
            post(folio, codeId("ROOM_CHARGE"), "300.00")
            val posting = postings(folio).single().uuid("id")
            val base = "/api/v1/folios/$folio"

            refused(output, POST, "$base/postings/$posting/reverse", mapOf("reason" to withCvv), "reason")
            refused(
                output,
                POST,
                "$base/postings/$posting/adjust",
                mapOf("amount" to "1.00", "reason" to pan),
                "reason",
            )
            refused(
                output,
                POST,
                "$base/postings/transfer",
                mapOf("targetFolioId" to id(), "postingIds" to listOf(posting), "reason" to grouped),
                "reason",
            )
            refused(
                output,
                POST,
                "$base/postings/$posting/split",
                mapOf(
                    "by" to "PERCENT",
                    "parts" to
                        listOf(
                            mapOf("folioId" to folio, "percent" to "50"),
                            mapOf("folioId" to id(), "percent" to "50"),
                        ),
                    "reason" to pan,
                ),
                "reason",
            )
            refused(output, POST, "$base/reopen", mapOf("reason" to pan), "reason")
            refused(
                output,
                POST,
                "$base/postings",
                mapOf("transactionCodeId" to codeId("ROOM_CHARGE"), "unitPrice" to "10.00", "description" to grouped),
                "description",
            )

            withClue("o DEBUG da leitura do corpo registrou o objeto lido, com o valor mascarado") {
                logged(output) shouldContain "ReversalRequest(reason=**** **** **** 1111 ***)"
            }
            postings(folio).size shouldBe 1
            balance(folio) shouldBe "300.00"
            auditEntriesWithTheCardNumber() shouldBe 0L
        }

    @Test
    fun `a card number in a cash movement, a manual refund or a refund request is refused`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = id()
            refused(
                output,
                POST,
                "/api/v1/cashier-shifts/${id()}/movements",
                mapOf("type" to "SUPPLY", "amount" to "1.00", "reason" to pan),
                "reason",
            )
            refused(
                output,
                POST,
                "/api/v1/folios/$folio/payments/${id()}/refund",
                mapOf("amount" to "1.00", "reason" to withCvv),
                "reason",
            )
            refused(
                output,
                POST,
                "/api/v1/folios/$folio/payments/${id()}/refund",
                mapOf("amount" to "1.00", "reason" to "ok", "nsu" to pan),
                "nsu",
            )
            refused(
                output,
                POST,
                "/api/v1/folios/$folio/refund-requests",
                mapOf("paymentId" to id(), "amount" to "1.00", "reason" to grouped),
                "reason",
            )
            refused(
                output,
                POST,
                "/api/v1/cash-points",
                mapOf("name" to pan),
                "name",
            )
        }

    @Test
    fun `a card number in the NSU or the authorization of a payment or a pre-authorization is refused`(
        output: CapturedOutput,
    ): Unit =
        with(billing) {
            val folio = openFolio()
            val payments = "/api/v1/folios/$folio/payments"
            val pay = mapOf("method" to "CREDIT_CARD", "amount" to "10.00")
            refused(output, POST, payments, pay + mapOf("nsu" to pan), "nsu")
            refused(output, POST, payments, pay + mapOf("authorizationCode" to withCvv), "authorizationCode")
            val preAuth = mapOf("amount" to "100.00", "expiresAt" to inDays(1).toString())
            val preAuths = "/api/v1/folios/$folio/card-pre-authorizations"
            refused(output, POST, preAuths, preAuth + mapOf("authorizationCode" to pan), "authorizationCode")
            refused(
                output,
                POST,
                preAuths,
                preAuth + mapOf("authorizationCode" to "OK1", "nsu" to grouped),
                "nsu",
            )
            refused(
                output,
                POST,
                "$preAuths/${id()}/capture",
                mapOf("amount" to "10.00", "nsu" to pan),
                "nsu",
            )
            balance(folio) shouldBe "0.00"
            jdbc
                .sql("SELECT count(*) FROM billing.card_pre_authorization WHERE folio_id = :folio")
                .param("folio", folio)
                .query(Long::class.java)
                .single() shouldBe 0L
        }

    @Test
    fun `a card number in the pre-authorization of a check-in is refused`(output: CapturedOutput): Unit =
        refused(
            output,
            POST,
            "/api/v1/reservations/${id()}/check-in",
            mapOf(
                "guests" to listOf(mapOf("guestId" to id(), "primary" to true)),
                "preAuthorization" to
                    mapOf(
                        "amount" to "500.00",
                        "expiresAt" to inDays(2).toString(),
                        "authorizationCode" to pan,
                    ),
            ),
            "preAuthorization.authorizationCode",
        )

    @Test
    fun `a card number in the provider credential or in the webhook body is refused`(output: CapturedOutput) {
        refused(
            output,
            PUT,
            "/api/v1/payment-providers/$TEST_PSP/settings",
            mapOf("environment" to "HOMOLOGATION", "clientId" to pan, "clientSecret" to "segredo", "enabled" to false),
            "clientId",
        )

        val secret = iam.generateWebhookSecret(TEST_PSP)
        val response = mockMvc.pixWebhook(TEST_PSP, secret, """{"pix":[{"txid":"$pan"}]}""")
        response.status shouldBe 400
        response.getContentAsString(Charsets.UTF_8).let {
            it shouldContain "CARD_NUMBER_NOT_ACCEPTED"
            it shouldNotContain pan
        }
        logged(output) shouldNotContain pan
    }
}
