package com.zeny.hotel.guests

import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeService
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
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
    @Autowired private val service: GuestSensitiveDataPurgeService,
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

        service.run(SensitiveDataPurgeMode.SIMULATE)

        names.forEach { held(it).isNaN() shouldBe false }
        registry
            .get("zeny.guests.sensitive-data.purge.past-cap")
            .gauge()
            .value()
            .isNaN() shouldBe false
    }

    private fun held(reason: String): Double =
        registry
            .get("zeny.guests.sensitive-data.purge.held")
            .tag("reason", reason)
            .gauge()
            .value()
}
