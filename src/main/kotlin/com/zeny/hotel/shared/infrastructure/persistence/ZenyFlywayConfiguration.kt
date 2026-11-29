package com.zeny.hotel.shared.infrastructure.persistence

import com.zeny.hotel.shared.infrastructure.persistence.ModuleSchemasFlywayCustomizer.Companion.ROOT
import com.zeny.hotel.shared.infrastructure.persistence.ModuleSchemasFlywayCustomizer.Companion.SHARED_SCHEMA
import com.zeny.hotel.shared.infrastructure.persistence.ModuleSchemasFlywayCustomizer.Companion.moduleSchemas
import org.flywaydb.core.api.configuration.FluentConfiguration
import org.springframework.core.io.support.PathMatchingResourcePatternResolver

/**
 * A configuração do Flyway comum à aplicação ([ModuleSchemasFlywayCustomizer]) e ao ponto de entrada de migração
 * ([MigrationMain], M8 E14), para os dois enxergarem o mesmo banco: o histórico em `shared.flyway_schema_history`
 * (`defaultSchema`), os schemas de módulo descobertos nas pastas de [ROOT] (o Flyway cria os que faltarem) e o
 * placeholder `app_role`, o nome do papel da aplicação a quem as migrações concedem os privilégios.
 *
 * Não mexe nas `locations`: na aplicação elas vêm de `spring.flyway.locations` (os testes acrescentam as migrações de
 * apoio) e no ponto de entrada são parâmetro dele.
 */
object ZenyFlywayConfiguration {
    const val DEFAULT_LOCATION = "classpath:$ROOT"
    const val APP_ROLE_PLACEHOLDER = "app_role"

    @Suppress("SpreadOperator") // a API do Flyway é vararg; roda uma vez, na partida ou na migração
    fun apply(
        configuration: FluentConfiguration,
        appRole: String,
    ): FluentConfiguration {
        require(appRole.isNotBlank()) { "O nome do papel da aplicação (placeholder $APP_ROLE_PLACEHOLDER) está vazio" }
        val resolver = PathMatchingResourcePatternResolver(configuration.classLoader)
        val schemas = moduleSchemas(resolver.getResources("classpath*:$ROOT/*/*.sql").map { it.url.toString() })
        return configuration
            .defaultSchema(SHARED_SCHEMA)
            .schemas(*schemas.toTypedArray())
            .placeholders(configuration.placeholders + (APP_ROLE_PLACEHOLDER to appRole))
    }
}
