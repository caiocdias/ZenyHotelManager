package com.zeny.hotel.endofday

import com.zeny.hotel.endofday.application.CardPreAuthorizationsProperties
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import java.time.Duration

/** A validação no boot do horizonte do aviso das cauções (`zeny.endofday.card-pre-authorizations`, M7 E28, D2). */
class CardPreAuthorizationsPropertiesTest {
    @Test
    fun `the horizon from zero to thirty days is accepted`() {
        listOf(Duration.ZERO, Duration.ofDays(1), Duration.ofHours(7), Duration.ofDays(30)).forEach {
            CardPreAuthorizationsProperties(it).warningHorizon shouldBe it
        }
    }

    @Test
    fun `a negative horizon or one over thirty days is refused`() {
        listOf(Duration.ofSeconds(-1), Duration.ofDays(30).plusNanos(1), Duration.ofDays(365)).forEach {
            withClue(it) {
                shouldThrow<IllegalArgumentException> { CardPreAuthorizationsProperties(it) }
                    .message shouldContain "zeny.endofday.card-pre-authorizations.warning-horizon"
            }
        }
    }

    @Test
    fun `the horizon binds from the property in ISO-8601 and the application yaml default is one day`() {
        fun bind(value: String) =
            Binder(
                MapConfigurationPropertySource(mapOf("zeny.endofday.card-pre-authorizations.warning-horizon" to value)),
            ).bind("zeny.endofday.card-pre-authorizations", CardPreAuthorizationsProperties::class.java)
                .get()

        bind("PT0S").warningHorizon shouldBe Duration.ZERO
        bind("P30D").warningHorizon shouldBe Duration.ofDays(30)
        shouldThrow<Exception> { bind("P31D") }
        YamlPropertySourceLoader()
            .load("application.yaml", ClassPathResource("application.yaml"))
            .mapNotNull { it.getProperty("zeny.endofday.card-pre-authorizations.warning-horizon")?.toString() }
            .shouldContainExactly(listOf("P1D"))
    }
}
