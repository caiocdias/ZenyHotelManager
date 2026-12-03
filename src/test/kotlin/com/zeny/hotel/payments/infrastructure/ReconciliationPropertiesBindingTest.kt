package com.zeny.hotel.payments.infrastructure

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource
import java.time.Duration

/** O `application.yaml` liga o formato `default` e os prazos da conciliação (E05 do M7), sem subir o contexto. */
class ReconciliationPropertiesBindingTest {
    private fun bind(): PaymentsProperties {
        val sources = MutablePropertySources()
        YamlPropertySourceLoader()
            .load("application", ClassPathResource("application.yaml"))
            .forEach { sources.addLast(it) }
        return Binder(ConfigurationPropertySources.from(sources))
            .bind("zeny.payments", PaymentsProperties::class.java)
            .get()
    }

    @Test
    fun `o yaml traz o formato default igual ao padrao do codigo`() {
        val reconciliation = bind().reconciliation

        reconciliation.statementFormats["default"] shouldBe PaymentsProperties.StatementFormat(kind = "kind")
        reconciliation.edgeTolerance shouldBe Duration.ofMinutes(15)
        reconciliation.readDeadline shouldBe Duration.ofSeconds(60)
    }
}
