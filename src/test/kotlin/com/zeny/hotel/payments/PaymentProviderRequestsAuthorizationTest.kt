package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.iam.IamTestSupport
import com.zeny.hotel.iam.TestGrant
import com.zeny.hotel.shared.PermissionScope
import com.zeny.hotel.shared.UuidV7
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.asUser
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request

/**
 * A autorização da API dos pedidos ao provedor (D7 da E02 do M7, redespacho do testador): sem autenticação, `401` em
 * todas as operações; sem `payments.integration.manage`, `403` antes do `404` também no `dismiss` de um pedido
 * inexistente (não revela existência), e nenhuma entrada nova na trilha em nenhum desses casos.
 */
@IntegrationTest
@Import(IamTestConfiguration::class)
class PaymentProviderRequestsAuthorizationTest(
    @Autowired private val iam: IamTestSupport,
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `without authentication the list, retry and dismiss are 401 with no trail`() {
        val trailBefore = trailSize()
        val unknown = UuidV7.generate()

        assertSoftly {
            listOf(GET to PATH, POST to "$PATH/$unknown/retry", POST to "$PATH/$unknown/dismiss").forEach { (m, p) ->
                withClue("$m $p") { anonymous(m, p) shouldBe UNAUTHORIZED }
            }
        }

        trailSize() shouldBe trailBefore
    }

    @Test
    fun `without integration manage an unknown request is 403 on retry and dismiss, never 404`(): Unit =
        with(iam) {
            val settingsAdmin =
                createUserWith(
                    TestGrant(
                        PaymentsPermissions.permissions.single { it.code == PaymentsPermissions.SETTINGS_MANAGE },
                        PermissionScope.ALL,
                    ),
                ).id.value
            val nobody = createUser().id.value
            val unknown = UuidV7.generate()
            val trailBefore = trailSize()

            assertSoftly {
                listOf(settingsAdmin, nobody).forEach { user ->
                    listOf("retry", "dismiss").forEach { action ->
                        withClue("$user $action") {
                            call(POST, "$PATH/$unknown/$action", asUser(user)).problem(FORBIDDEN, "PERMISSION_DENIED")
                        }
                    }
                }
            }

            trailSize() shouldBe trailBefore
        }

    private fun anonymous(
        method: HttpMethod,
        path: String,
    ): Int =
        mockMvc
            .request(method, path)
            .andReturn()
            .response.status

    private fun trailSize(): Long = jdbc.sql("SELECT count(*) FROM audit.audit_entry").query(Long::class.java).single()

    private companion object {
        const val PATH = "/api/v1/payment-provider-requests"
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
    }
}
