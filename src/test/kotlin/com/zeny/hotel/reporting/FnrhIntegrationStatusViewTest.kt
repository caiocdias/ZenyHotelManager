package com.zeny.hotel.reporting

import com.zeny.hotel.reporting.application.ReportingQueries
import com.zeny.hotel.testsupport.IntegrationTest
import com.zeny.hotel.testsupport.resetFnrhSettings
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

/**
 * O sinal `fnrh.report_integration_status` lido por `ReportingQueries.fnrhIntegrationConfigured()` (M8 E19): `false`
 * na semente desligada, `true` com a configuração ligada e completa. O teste não chama a rede: só grava a linha única
 * da configuração e a devolve à semente em `finally`.
 */
@IntegrationTest
class FnrhIntegrationStatusViewTest(
    @Autowired private val queries: ReportingQueries,
    @Autowired private val jdbc: JdbcClient,
    @Autowired private val transactions: TransactionTemplate,
) {
    @Test
    fun `the signal follows the settings from the seed to enabled and back`() {
        jdbc.resetFnrhSettings()
        queries.fnrhIntegrationConfigured() shouldBe false

        try {
            jdbc
                .sql(
                    "UPDATE fnrh.settings SET username = 'u', password = 'p', default_cpf = 'c', enabled = TRUE",
                ).update()
            queries.fnrhIntegrationConfigured() shouldBe true
        } finally {
            jdbc.resetFnrhSettings()
        }

        queries.fnrhIntegrationConfigured() shouldBe false
    }

    @Test
    fun `no settings row reads as not configured`() {
        // A linha única some só dentro de uma transação revertida: o banco compartilhado mantém a semente.
        transactions.execute { status ->
            jdbc.sql("DELETE FROM fnrh.settings").update()
            queries.fnrhIntegrationConfigured() shouldBe false
            status.setRollbackOnly()
        }
        jdbc.sql("SELECT count(*) FROM fnrh.settings").query(Int::class.java).single() shouldBe 1
    }
}
