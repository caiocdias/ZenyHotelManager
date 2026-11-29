package com.zeny.hotel.shared.infrastructure.persistence

import org.flywaydb.core.Flyway
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource

/**
 * O que o Flyway faz na partida da aplicação (M8 E14), por `zeny.flyway.mode` (variável `ZENY_FLYWAY_MODE`):
 *
 * - [VALIDATE], o padrão: só confere o banco. As migrações rodam antes, no container de migração ([MigrationMain]),
 *   com o dono dos schemas, e a aplicação não recebe as credenciais dele (`ZENY_DB_MIGRATION_*`). Com migração
 *   pendente (ou aplicada diferente da do código), a partida falha com a exceção do Flyway, que a nomeia; uma
 *   migração mais nova já aplicada, que esta versão não conhece, é tolerada (padrão `*:future` do Flyway), para a
 *   versão anterior da aplicação subir depois de uma migração aditiva (rollback de versão).
 * - [MIGRATE]: migra na partida, como antes da E14, com o dono dos schemas de `spring.flyway.user`/`password`. É o do
 *   profile `local` (`bootRun`) e dos testes de integração.
 */
enum class FlywayMode { MIGRATE, VALIDATE }

/** A estratégia do Flyway na partida, pelo [mode]. */
class FlywayModeStrategy(
    val mode: FlywayMode,
) : FlywayMigrationStrategy {
    override fun migrate(flyway: Flyway) {
        when (mode) {
            FlywayMode.MIGRATE -> flyway.migrate()
            FlywayMode.VALIDATE -> flyway.validate()
        }
    }
}

@Configuration(proxyBeanMethods = false)
class FlywayModeConfiguration(
    @Value("\${zeny.flyway.mode:validate}") private val mode: FlywayMode,
) {
    @Bean
    fun flywayModeStrategy(): FlywayModeStrategy = FlywayModeStrategy(mode)

    /**
     * Em [FlywayMode.VALIDATE], o Flyway conecta **sempre** com o DataSource da aplicação (o papel restrito), mesmo que
     * um profile defina `spring.flyway.user`/`password`/`url` (o `local` define): a conferência não precisa do dono dos
     * schemas, e a aplicação não abre conexão com ele.
     */
    @Bean
    fun flywayValidateDataSourceCustomizer(dataSource: DataSource): FlywayConfigurationCustomizer =
        FlywayConfigurationCustomizer { configuration ->
            if (mode == FlywayMode.VALIDATE) configuration.dataSource(dataSource)
        }
}
