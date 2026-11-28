package com.zeny.hotel.shared.web

import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

/**
 * O `Strict-Transport-Security` é do proxy (Caddy, `docker/caddy/Caddyfile.prod`), não da aplicação: em `prod`, o
 * `forward-headers-strategy: native` faz a requisição que chega do Caddy com `X-Forwarded-Proto: https` ser segura
 * para a aplicação, e o HSTS do Spring Security sairia junto com o do Caddy, com outro valor. Aqui a requisição é
 * segura (`secure(true)`), nas duas cadeias de segurança, e a resposta não traz o cabeçalho.
 */
@IntegrationTest
class HstsOwnedByProxyTest(
    @Autowired private val mockMvc: MockMvc,
) {
    @Test
    fun `a cadeia de usuario nao escreve HSTS numa requisicao segura`() {
        val response = mockMvc.get("/api/v1/meta/version") { secure = true }.andReturn().response

        assertSoftly {
            response.status shouldBe 200
            response.getHeader(HSTS) shouldBe null
        }
    }

    @Test
    fun `a cadeia das credenciais de servico nao escreve HSTS numa requisicao segura`() {
        val response = mockMvc.get("/api/v1/print-agents/me/jobs") { secure = true }.andReturn().response

        assertSoftly {
            response.status shouldBe 401
            response.getHeader(HSTS) shouldBe null
        }
    }

    private companion object {
        const val HSTS = "Strict-Transport-Security"
    }
}
