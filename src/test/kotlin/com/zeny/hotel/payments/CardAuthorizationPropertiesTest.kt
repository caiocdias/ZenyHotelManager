package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.PaymentsConfiguration
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration

/** `zeny.payments.tef.pre-authorization-validity` (E19 do M7): padrão `P7D`, de `P1D` a `P30D`; fora, o boot falha. */
class CardAuthorizationPropertiesTest {
    private val runner = ApplicationContextRunner().withUserConfiguration(PaymentsConfiguration::class.java)

    @Test
    fun `the default is 7 days and the bounds 1 and 30 days are accepted`() {
        runner.run { context ->
            context.startupFailure.shouldBeNull()
            context.getBean(PaymentsProperties::class.java).tef.preAuthorizationValidity shouldBe Duration.ofDays(7)
        }
        listOf("P1D", "P30D").forEach { value ->
            runner.withPropertyValues("zeny.payments.tef.pre-authorization-validity=$value").run { context ->
                withClue(value) { context.startupFailure.shouldBeNull() }
            }
        }
    }

    @Test
    fun `a validity outside 1 to 30 days stops the boot`() {
        listOf("PT23H", "P31D", "PT0S", "-P1D").forEach { value ->
            runner.withPropertyValues("zeny.payments.tef.pre-authorization-validity=$value").run { context ->
                withClue(value) { context.startupFailure.shouldNotBeNull() }
            }
        }
    }
}

/**
 * `zeny.payments.smart-pos.pre-authorization-validity` (E23 do M7): padrão `P7D`, de `P1D` a `P30D`; fora, o boot
 * falha.
 */
class SmartPosPreAuthorizationValidityPropertiesTest {
    private val runner = ApplicationContextRunner().withUserConfiguration(PaymentsConfiguration::class.java)

    @Test
    fun `the default is 7 days and the bounds 1 and 30 days are accepted`() {
        runner.run { context ->
            context.startupFailure.shouldBeNull()
            context.getBean(PaymentsProperties::class.java).smartPos.preAuthorizationValidity shouldBe
                Duration.ofDays(7)
        }
        listOf("P1D", "P30D").forEach { value ->
            runner.withPropertyValues("zeny.payments.smart-pos.pre-authorization-validity=$value").run { context ->
                withClue(value) { context.startupFailure.shouldBeNull() }
            }
        }
    }

    @Test
    fun `a validity outside 1 to 30 days stops the boot`() {
        listOf("PT23H", "P31D", "PT0S", "-P1D").forEach { value ->
            runner.withPropertyValues("zeny.payments.smart-pos.pre-authorization-validity=$value").run { context ->
                withClue(value) { context.startupFailure.shouldNotBeNull() }
            }
        }
    }
}
