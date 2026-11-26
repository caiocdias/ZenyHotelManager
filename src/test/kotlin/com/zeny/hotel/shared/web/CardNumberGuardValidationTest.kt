package com.zeny.hotel.shared.web

import apiexample.CardGuardExampleConfiguration
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * A guarda `@NoCardNumber` na validação da API (M7 E21, D2): o erro `CARD_NUMBER_NOT_ACCEPTED` no problema e no campo,
 * sem o valor, vencendo as outras violações de validação, pelos dois caminhos do Spring (corpo e parâmetro); o erro de
 * leitura do corpo segue `VALIDATION_FAILED`.
 */
@IntegrationTest
@Import(CardGuardExampleConfiguration::class)
@WithMockUser
class CardNumberGuardValidationTest(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jsonMapper: JsonMapper,
) {
    private val pan = "4111 1111 1111 1111"

    @Test
    fun `a card number in a body field is refused with the guard code on the problem and on the field`() {
        val (body, problem) = post("""{"reason": "$pan", "name": "ok"}""")

        problem["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        problem["status"].asInt() shouldBe 400
        val errors = problem["errors"].toList()
        errors shouldHaveSize 1
        errors[0]["field"].asString() shouldBe "reason"
        errors[0]["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        body shouldNotContain pan
        body shouldNotContain "4111"
    }

    @Test
    fun `the guard code wins over another violation in the same body`() {
        val (body, problem) = post("""{"reason": "$pan", "name": ""}""")

        problem["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        val codesByField = problem["errors"].toList().associate { it["field"].asString() to it["code"].asString() }
        codesByField["reason"] shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        codesByField["name"] shouldBe "NOT_BLANK"
        body shouldNotContain "4111"
    }

    @Test
    fun `a card number inside a list of texts is refused`() {
        val (_, problem) = post("""{"name": "ok", "notes": ["livre", "cartao 4111-1111-1111-1111 123"]}""")

        problem["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        problem["errors"].toList().map { it["code"].asString() } shouldBe listOf("CARD_NUMBER_NOT_ACCEPTED")
    }

    @Test
    fun `a text that is not a card number, or a null one, passes`() {
        mockMvc
            .post("/api/v1/card-guard-examples") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"reason": "E00038166202611261230a1b2c3d4e5f", "name": "ok"}"""
            }.andExpect { status { isOk() } }
        mockMvc
            .post("/api/v1/card-guard-examples") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"reason": null, "name": "ok"}"""
            }.andExpect { status { isOk() } }
    }

    @Test
    fun `a card number in a method validated parameter is refused with the guard code`() {
        val response =
            mockMvc
                .get("/api/v1/card-guard-examples/search") { param("q", pan) }
                .andExpect { status { isBadRequest() } }
                .andReturn()
                .response
        val body = response.getContentAsString(Charsets.UTF_8)
        val problem = jsonMapper.readTree(body)

        problem["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        val errors = problem["errors"].toList()
        errors shouldHaveSize 1
        errors[0]["field"].asString() shouldBe "q"
        errors[0]["code"].asString() shouldBe "CARD_NUMBER_NOT_ACCEPTED"
        body shouldNotContain "4111"
    }

    @Test
    fun `a body read error stays VALIDATION_FAILED and the card number is not echoed`() {
        val (body, problem) = post("""{"reason": "$pan", "name": "ok", "amount": "abc"}""")

        problem["code"].asString() shouldBe "VALIDATION_FAILED"
        problem["errors"].toList().map { it["field"].asString() } shouldBe listOf("amount")
        body shouldNotContain "4111"
    }

    private fun post(content: String): Pair<String, JsonNode> {
        val response =
            mockMvc
                .post("/api/v1/card-guard-examples") {
                    contentType = MediaType.APPLICATION_JSON
                    this.content = content
                }.andExpect { status { isBadRequest() } }
                .andReturn()
                .response
        val body = response.getContentAsString(Charsets.UTF_8)
        return body to jsonMapper.readTree(body)
    }
}
