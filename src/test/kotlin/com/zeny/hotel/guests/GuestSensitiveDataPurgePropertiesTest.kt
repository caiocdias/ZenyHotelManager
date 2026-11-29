package com.zeny.hotel.guests

import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeConfiguration
import com.zeny.hotel.guests.application.GuestSensitiveDataPurgeProperties
import com.zeny.hotel.guests.application.SensitiveDataPurgeMode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration

/**
 * A configuração do expurgo dos dados sensíveis conferida no boot (M8 E16, Task 1): `mode` conhecido; `retention` e
 * `fnrh-hold-cap` positivos e em dias inteiros; qualquer outro valor impede a partida.
 */
class GuestSensitiveDataPurgePropertiesTest {
    private val runner =
        ApplicationContextRunner().withUserConfiguration(
            GuestSensitiveDataPurgeConfiguration::class.java,
        )

    @Test
    fun `without properties the purge simulates with 30 days of retention and cap`() {
        runner.run {
            val properties = it.getBean(GuestSensitiveDataPurgeProperties::class.java)
            properties.mode shouldBe SensitiveDataPurgeMode.SIMULATE
            properties.retention shouldBe Duration.ofDays(30)
            properties.fnrhHoldCap shouldBe Duration.ofDays(30)
            properties.interval shouldBe Duration.ofDays(7)
            properties.initialDelay shouldBe Duration.ofMinutes(15)
        }
    }

    @Test
    fun `invalid configuration fails startup`() {
        listOf(
            "mode=TURBO",
            "retention=P0D",
            "retention=-P1D",
            "retention=PT36H",
            "retention=P1DT1H",
            "fnrh-hold-cap=-P1D",
            "fnrh-hold-cap=P0D",
            "fnrh-hold-cap=PT12H",
            "interval=PT0S",
        ).forEach { property ->
            runner.withPropertyValues("zeny.guests.sensitive-data-purge.$property").run {
                withClue(property) { assertThat(it).hasFailed() }
            }
        }
    }

    @Test
    fun `valid configuration is accepted`() {
        runner
            .withPropertyValues(
                "zeny.guests.sensitive-data-purge.mode=purge",
                "zeny.guests.sensitive-data-purge.retention=P90D",
                "zeny.guests.sensitive-data-purge.fnrh-hold-cap=P1D",
            ).run {
                val properties = it.getBean(GuestSensitiveDataPurgeProperties::class.java)
                properties.mode shouldBe SensitiveDataPurgeMode.PURGE
                properties.retention shouldBe Duration.ofDays(90)
                properties.fnrhHoldCap shouldBe Duration.ofDays(1)
            }
    }
}
