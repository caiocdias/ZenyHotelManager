package com.zeny.hotel.guests

import com.zeny.hotel.guests.infrastructure.GuestSensitiveDataPurgeJob
import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource

/**
 * As métricas do expurgo dos dados sensíveis valem `NaN` antes da primeira execução. Contexto próprio (a propriedade
 * abaixo o separa dos contextos em cache) para nenhuma outra classe ter rodado o expurgo antes.
 */
@IntegrationTest
@TestPropertySource(properties = ["zeny.guests.sensitive-data-purge.fnrh-hold-cap=P31D"])
class GuestSensitiveDataPurgeMetricsTest(
    @Autowired private val registry: MeterRegistry,
    @Autowired private val job: GuestSensitiveDataPurgeJob,
) {
    @Test
    fun `metrics are NaN before the first run and numbers after it`() {
        val names = listOf("in_house", "fnrh_blocking", "fnrh_capped")
        names.forEach { held(it).isNaN() shouldBe true }
        registry
            .get("zeny.guests.sensitive-data.purge.past-cap")
            .gauge()
            .value()
            .isNaN() shouldBe true

        gauge("failed").isNaN() shouldBe true
        gauge("last-run").isNaN() shouldBe true

        job.purgeNow()

        gauge("failed") shouldBe 0.0
        // Um instante em segundos epoch, de agora (o relógio dos testes pode estar adiantado, daí a folga larga).
        (gauge("last-run") > MIN_EPOCH_SECONDS) shouldBe true
        names.forEach { held(it).isNaN() shouldBe false }
        registry
            .get("zeny.guests.sensitive-data.purge.past-cap")
            .gauge()
            .value()
            .isNaN() shouldBe false
    }

    private fun gauge(name: String): Double = registry.get("zeny.guests.sensitive-data.purge.$name").gauge().value()

    private fun held(reason: String): Double =
        registry
            .get("zeny.guests.sensitive-data.purge.held")
            .tag("reason", reason)
            .gauge()
            .value()

    private companion object {
        const val MIN_EPOCH_SECONDS = 1_700_000_000.0
    }
}
