package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_PRODUCTION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_READ_TIMEOUT
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.PSP_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.withClue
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
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.PUT
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ataques à configuração por provedor (D6 da E01 do M7) que o teste da API não cobre: dois `PUT` simultâneos com o
 * mesmo `If-Match` (um vence, o outro é recusado, nenhuma escrita se perde) e corpos malformados que carregam o
 * segredo, que nunca volta na resposta nem vai ao log.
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
class PaymentProviderSettingsRaceAndMalformedTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val mockMvc: MockMvc,
) {
    private val path = "/api/v1/payment-providers/$TEST_PSP/settings"
    private val secret = "segredo-Truncado-Marcador-5531"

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
    fun `two PUTs with the same If-Match - one wins, the other is refused, and no write is lost`(): Unit =
        with(iam) {
            repeat(ROUNDS) { round ->
                val etag = etagOf()
                val trailBefore = trailCount()
                val barrier = CyclicBarrier(2)
                val pool = Executors.newFixedThreadPool(2)
                val responses =
                    try {
                        listOf("cliente-a-$round", "cliente-b-$round")
                            .map { clientId ->
                                pool.submit<Pair<String, MockHttpServletResponse>> {
                                    barrier.await(BARRIER_S, TimeUnit.SECONDS)
                                    clientId to
                                        call(PUT, path, asAdmin(), body(clientId), ifMatch = etag)
                                }
                            }.map { it.get(DONE_S, TimeUnit.SECONDS) }
                    } finally {
                        pool.shutdownNow()
                    }

                withClue("rodada $round: ${responses.map { it.second.status }}") {
                    val statuses = responses.map { it.second.status }.sorted()
                    statuses.first() shouldBe 200
                    (statuses.last() in setOf(409, 412)) shouldBe true
                    val (winner, response) = responses.single { it.second.status == 200 }
                    val read = call(GET, path, asAdmin())
                    read.ok()["clientId"].asString() shouldBe winner
                    read.getHeader(HttpHeaders.ETAG) shouldBe response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
                    trailCount() shouldBe trailBefore + 1
                }
            }
        }

    @Test
    fun `a body truncated inside the clientSecret is 400 and the secret goes neither to the response nor to the log`(
        output: CapturedOutput,
    ): Unit =
        with(iam) {
            val logStart = output.all.length
            val etag = etagOf()
            val truncated =
                """{"environment":"HOMOLOGATION","clientId":"cli","enabled":true,"clientSecret":"$secret"""
            val wrongType =
                """{"environment":"HOMOLOGATION","clientId":"cli","enabled":true,"clientSecret":{"v":"$secret"}}"""
            val trailing =
                """{"environment":"HOMOLOGATION","clientId":"cli","enabled":true,"clientSecret":"x"} "$secret""""
            val badEnvironment =
                """{"environment":"$secret","clientId":"cli","enabled":true,"clientSecret":"x"}"""

            for ((name, raw) in listOf(
                "truncado" to truncated,
                "tipo errado" to wrongType,
                "lixo no fim" to trailing,
                "ambiente inválido" to badEnvironment,
            )) {
                withClue(name) {
                    val response = rawPut(raw, etag)
                    response.status shouldBe 400
                    response.getContentAsString(Charsets.UTF_8) shouldNotContain "Marcador-5531"
                }
            }
            etagOf() shouldBe etag
            output.all.substring(logStart) shouldNotContain "Marcador-5531"
        }

    private fun rawPut(
        raw: String,
        etag: String,
    ): MockHttpServletResponse =
        mockMvc
            .request(PUT, path) {
                with(iam.asAdmin())
                header(HttpHeaders.IF_MATCH, etag)
                contentType = MediaType.APPLICATION_JSON
                content = raw
            }.andReturn()
            .response

    private fun body(clientId: String) =
        mapOf(
            "environment" to "HOMOLOGATION",
            "clientId" to clientId,
            "clientSecret" to "segredo-$clientId",
            "enabled" to true,
        )

    private fun IamTestSupport.etagOf(): String {
        val response = call(GET, path, asAdmin())
        response.status shouldBe 200
        return response.getHeader(HttpHeaders.ETAG).shouldNotBeNull()
    }

    private fun trailCount(): Long =
        jdbc
            .sql(
                "SELECT count(*) FROM audit.audit_entry WHERE action = 'payments.provider-settings.update' " +
                    "AND entity_id = 'TEST_PSP'",
            ).query(Long::class.java)
            .single()

    private companion object {
        const val ROUNDS = 5
        const val BARRIER_S = 10L
        const val DONE_S = 30L
    }
}
