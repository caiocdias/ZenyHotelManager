package com.zeny.hotel.payments

import com.zeny.hotel.payments.infrastructure.PaymentsConfiguration
import com.zeny.hotel.payments.infrastructure.PaymentsProperties
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration

/**
 * Os terminais do Smart POS e os padrões de `zeny.payments.smart-pos` (D1, D2, D6 e D8 da E18 do M7), validados no
 * boot: um apelido ou um id remoto fora do formato impede o contexto de subir.
 */
class SmartPosPropertiesTest {
    private val runner = ApplicationContextRunner().withUserConfiguration(PaymentsConfiguration::class.java)

    @Test
    fun `by default there is no terminal and the defaults are the plan's`() {
        runner.run { context ->
            context.startupFailure.shouldBeNull()
            val smartPos = context.getBean(PaymentsProperties::class.java).smartPos
            smartPos.terminals.shouldBeEmpty()
            smartPos.intentValidity shouldBe Duration.ofMinutes(5)
            smartPos.expiryGrace shouldBe Duration.ofMinutes(2)
            smartPos.lateNoticeWindow shouldBe Duration.ofDays(1)
            smartPos.pollingEnabled shouldBe true
            smartPos.checks.interval shouldBe Duration.ofSeconds(30)
            smartPos.checks.batchSize shouldBe 50
        }
    }

    @Test
    fun `terminals in the format are bound, the remote id may pass 32 characters and 12 digits`() {
        val remote = "PAX_A910__SMARTPOS1234567890"
        runner
            .withPropertyValues(
                "zeny.payments.smart-pos.terminals.POS-1=$remote",
                "zeny.payments.smart-pos.terminals.POS2=12345678901234567890",
            ).run { context ->
                context.startupFailure.shouldBeNull()
                val terminals = context.getBean(PaymentsProperties::class.java).smartPos.terminals
                terminals["POS-1"] shouldBe remote
                terminals["POS2"].shouldNotBeNull()
            }
    }

    @Test
    fun `an alias outside the format, including one with 13 digits, or a malformed remote id stops the boot`() {
        val invalid =
            listOf(
                "zeny.payments.smart-pos.terminals.pos1=ABC",
                "zeny.payments.smart-pos.terminals.POS.ONE=ABC",
                "zeny.payments.smart-pos.terminals.${"A".repeat(33)}=ABC",
                "zeny.payments.smart-pos.terminals.1234567890123=ABC",
                "zeny.payments.smart-pos.terminals.POS1=ABC DEF",
                "zeny.payments.smart-pos.terminals.POS1=${"A".repeat(65)}",
                "zeny.payments.smart-pos.terminals.POS1= ",
                "zeny.payments.smart-pos.intent-validity=PT0S",
                "zeny.payments.smart-pos.intent-validity=PT61M",
                "zeny.payments.smart-pos.checks.batch-size=0",
            )
        for (property in invalid) {
            runner.withPropertyValues(property).run { context ->
                withClue(property) { context.startupFailure.shouldNotBeNull() }
            }
        }
    }
}
