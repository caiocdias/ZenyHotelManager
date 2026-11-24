package com.zeny.hotel.payments

import com.zeny.hotel.iam.IamTestConfiguration
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_PRODUCTION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.ACQUIRER_READ_TIMEOUT
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.PSP_HOMOLOGATION
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_ACQUIRER
import com.zeny.hotel.payments.IntegratedProvidersTestConfiguration.Companion.TEST_PSP
import com.zeny.hotel.payments.application.PaymentProviderSettingsInitializer
import com.zeny.hotel.payments.infrastructure.PaymentProviderSettingsStartupRunner
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource

/**
 * O inicializador da configuração por provedor (D6 da E01 do M7): no boot, cria a linha (versão 0, desligada, em
 * homologação e sem credencial) de cada adaptador integrado registrado, e só dele (o `MANUAL` não tem); rodar de novo,
 * como num segundo boot, não cria nem muda nada, nem a configuração já gravada.
 */
@IntegrationTest
@Import(IamTestConfiguration::class, IntegratedProvidersTestConfiguration::class)
@TestPropertySource(properties = [PSP_HOMOLOGATION, ACQUIRER_HOMOLOGATION, ACQUIRER_PRODUCTION, ACQUIRER_READ_TIMEOUT])
class PaymentProviderSettingsInitializerTest(
    @Autowired private val initializer: PaymentProviderSettingsInitializer,
    @Autowired private val runner: PaymentProviderSettingsStartupRunner,
    @Autowired private val jdbc: JdbcClient,
) {
    @AfterEach
    fun resetRows() {
        jdbc
            .sql(
                "UPDATE payments.provider_settings SET environment = 'HOMOLOGATION', client_id = NULL, " +
                    "client_secret = NULL, enabled = FALSE WHERE code IN ('TEST_PSP', 'TEST_ACQUIRER')",
            ).update()
    }

    @Test
    fun `the boot created one row per integrated adapter and none for MANUAL`() {
        val codes = rows().map { it.code }

        codes.filter { it.startsWith("TEST_") } shouldContainExactlyInAnyOrder listOf("TEST_PSP", "TEST_ACQUIRER")
        codes.filter { it == "MANUAL" }.shouldBeEmpty()
    }

    @Test
    fun `a missing row is created at version 0, off, in homologation and without credential`() {
        jdbc.sql("DELETE FROM payments.provider_settings WHERE code = 'TEST_ACQUIRER'").update()

        initializer.ensureInitialized() shouldContainExactly setOf(TEST_ACQUIRER)

        row(TEST_ACQUIRER) shouldBe Row("TEST_ACQUIRER", "HOMOLOGATION", null, null, false, 0)
    }

    @Test
    fun `two boots in a row create nothing and keep the stored configuration`() {
        jdbc
            .sql(
                "UPDATE payments.provider_settings SET environment = 'PRODUCTION', client_id = 'x', " +
                    "client_secret = 'y', enabled = TRUE, version = version + 1 WHERE code = 'TEST_PSP'",
            ).update()
        val before = rows()

        repeat(2) { runner.run(DefaultApplicationArguments()) }

        initializer.ensureInitialized().shouldBeEmpty()
        rows() shouldBe before
        row(TEST_PSP).environment shouldBe "PRODUCTION"
    }

    private data class Row(
        val code: String,
        val environment: String,
        val clientId: String?,
        val clientSecret: String?,
        val enabled: Boolean,
        val version: Long,
    )

    private fun rows(): List<Row> =
        jdbc
            .sql(
                "SELECT code, environment, client_id, client_secret, enabled, version " +
                    "FROM payments.provider_settings ORDER BY code",
            ).query { rs, _ ->
                Row(
                    rs.getString("code"),
                    rs.getString("environment"),
                    rs.getString("client_id"),
                    rs.getString("client_secret"),
                    rs.getBoolean("enabled"),
                    rs.getLong("version"),
                )
            }.list()

    private fun row(code: PaymentProviderCode): Row = rows().single { it.code == code.value }
}
