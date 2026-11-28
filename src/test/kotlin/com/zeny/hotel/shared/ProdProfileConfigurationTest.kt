package com.zeny.hotel.shared

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/**
 * Configuração do profile `prod` (M8 E11, ARCHITECTURE §15.2): o `application.yaml` é carregado pelo config data do
 * Spring Boot com o profile `prod` ativo e sem as fontes de variáveis de ambiente e de propriedades do sistema, para o
 * resultado não depender da máquina. Integrações não homologadas desligadas e superfície pública fechada. A FNRH não
 * tem chave de liga/desliga aqui (a conexão vem da configuração gravada no banco): não é coberta por este teste.
 */
class ProdProfileConfigurationTest {
    private val environment: StandardEnvironment =
        StandardEnvironment().also { env ->
            env.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
            env.propertySources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)
            env.setActiveProfiles("prod")
            // Só o application.yaml da aplicação: o config/application.yaml dos testes fica de fora.
            env.propertySources.addFirst(
                MapPropertySource("only-main-config", mapOf("spring.config.location" to "classpath:/application.yaml")),
            )
            ConfigDataEnvironmentPostProcessor.applyTo(env)
        }

    private fun property(name: String): String? = environment.getProperty(name)

    @Test
    fun `provedores de pagamento falsos e reais ficam desligados`() {
        property("zeny.payments.allow-fake-provider") shouldBe "false"
        property("zeny.payments.pix-provider").orEmpty() shouldBe ""
        property("zeny.payments.card-provider").orEmpty() shouldBe ""
        property("zeny.payments.tef.enabled") shouldBe "false"
    }

    @Test
    fun `nenhum terminal Smart POS configurado`() {
        val names =
            environment.propertySources
                .filterIsInstance<EnumerablePropertySource<*>>()
                .flatMap { it.propertyNames.asList() }
                .filter { it.startsWith(TERMINALS) && it != TERMINALS }
        names shouldBe emptyList()
    }

    @Test
    fun `documentacao da API desligada`() {
        property("springdoc.api-docs.enabled") shouldBe "false"
        property("springdoc.swagger-ui.enabled") shouldBe "false"
    }

    @Test
    fun `actuator so expoe health e prometheus e sem acesso por padrao`() {
        property("management.endpoints.access.default") shouldBe "none"
        val exposed =
            property("management.endpoints.web.exposure.include")
                .orEmpty()
                .split(",")
                .map { it.trim() }
        exposed shouldContainExactlyInAnyOrder listOf("health", "prometheus")
    }

    @Test
    fun `log de acesso do Tomcat desligado e log estruturado ECS`() {
        (property("server.tomcat.accesslog.enabled") ?: "false") shouldBe "false"
        property("logging.structured.format.console") shouldBe "ecs"
    }

    @Test
    fun `cabecalhos do proxy aceitos`() {
        property("server.forward-headers-strategy") shouldBe "native"
    }

    private companion object {
        const val TERMINALS = "zeny.payments.smart-pos.terminals"
    }
}
