package com.zeny.hotel.billing

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.FakePspIntegrationTest
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.generateWebhookSecret
import com.zeny.hotel.payments.pixWebhook
import com.zeny.hotel.payments.resetWebhookSecrets
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * Precedência do erro da guarda de PAN em DTOs reais (M7 E21): o PAN vence outra violação de validação (campo
 * obrigatório ausente) e é achado em lista pelo caminho de validação por método (webhook); o valor nunca volta.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = [FakePspIntegrationTest.ALLOW_FAKE])
class CardNumberGuardPrecedenceApiTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val mockMvc: MockMvc,
    @Autowired jsonMapper: JsonMapper,
    @Autowired private val jdbc: JdbcClient,
) {
    private val billing = BillingTestSupport(iam, mockMvc, jsonMapper)
    private val pan = "4111 1111 1111 1111"

    @AfterEach
    fun resetSecrets() {
        jdbc.resetWebhookSecrets()
    }

    @Test
    fun `a card number plus a missing required field answers with the guard code, listing both violations`(): Unit =
        with(billing) {
            val response =
                call(
                    POST,
                    "/api/v1/cashier-shifts/${UUID.randomUUID()}/movements",
                    admin,
                    mapOf("type" to "SUPPLY", "reason" to pan),
                )
            val problem = response.problem(400, "CARD_NUMBER_NOT_ACCEPTED")
            val codes = problem["errors"].toList().associate { it["field"].asString() to it["code"].asString() }
            codes["reason"] shouldBe "CARD_NUMBER_NOT_ACCEPTED"
            codes.containsKey("amount") shouldBe true
            response.getContentAsString(Charsets.UTF_8) shouldNotContain "4111"
        }

    @Test
    fun `a card number in a list item of the webhook body, by the method validation path, is refused`() {
        val secret = iam.generateWebhookSecret(TEST_PSP)

        val response = mockMvc.pixWebhook(TEST_PSP, secret, """{"pix":[{"txid":"abc123"},{"txid":"$pan"}]}""")

        response.status shouldBe 400
        val text = response.getContentAsString(Charsets.UTF_8)
        text.contains("\"code\":\"CARD_NUMBER_NOT_ACCEPTED\"") shouldBe true
        text shouldNotContain "4111"
    }
}
