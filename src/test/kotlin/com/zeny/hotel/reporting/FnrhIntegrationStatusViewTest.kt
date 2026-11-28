package com.zeny.hotel.reporting

import com.zeny.hotel.reporting.application.ReportingQueries
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * O sinal `fnrh.report_integration_status` lido por `ReportingQueries.fnrhIntegrationConfigured()` (M8 E19): `false`
 * na semente desligada, `true` com a configuração ligada e completa. O teste não chama a rede: só grava a linha única
 * da configuração e a devolve à semente em `finally`.
 */
@IntegrationTest
class FnrhIntegrationStatusViewTest(
    @Autowired private val queries: ReportingQueries,
    @Autowired private val jdbc: JdbcClient,
) {
    @Test
    fun `the signal follows the settings from the seed to enabled and back`() {
        resetSeed()
        queries.fnrhIntegrationConfigured() shouldBe false

        try {
            jdbc
                .sql(
                    "UPDATE fnrh.settings SET username = 'u', password = 'p', default_cpf = 'c', enabled = TRUE",
                ).update()
            queries.fnrhIntegrationConfigured() shouldBe true
        } finally {
            resetSeed()
        }

        queries.fnrhIntegrationConfigured() shouldBe false
    }

    private fun resetSeed() {
        jdbc
            .sql(
                "UPDATE fnrh.settings SET environment = 'HOMOLOGATION', username = NULL, password = NULL, " +
                    "default_cpf = NULL, enabled = FALSE",
            ).update()
    }
}
