package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.infrastructure.PaymentsProperties.Reconciliation
import com.zeny.hotel.payments.infrastructure.PaymentsProperties.StatementFormat
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration

/** A validação no boot das propriedades da conciliação (D2 a D4 da E05 do M7). */
class ReconciliationPropertiesTest {
    @Test
    fun `os padroes sao validos e trazem o formato default`() {
        val defaults = Reconciliation()

        defaults.edgeTolerance shouldBe Duration.ofMinutes(15)
        defaults.readDeadline shouldBe Duration.ofSeconds(60)
        defaults.statementFormats.keys shouldBe setOf("default")
    }

    @Test
    fun `read-deadline vai de 5 segundos a 5 minutos`() {
        shouldThrow<IllegalArgumentException> { Reconciliation(readDeadline = Duration.ofSeconds(4)) }
        shouldThrow<IllegalArgumentException> { Reconciliation(readDeadline = Duration.ofMinutes(5).plusSeconds(1)) }
        Reconciliation(readDeadline = Duration.ofSeconds(5))
        Reconciliation(readDeadline = Duration.ofMinutes(5))
    }

    @Test
    fun `edge-tolerance vai de zero a 2 horas`() {
        shouldThrow<IllegalArgumentException> { Reconciliation(edgeTolerance = Duration.ofSeconds(-1)) }
        shouldThrow<IllegalArgumentException> { Reconciliation(edgeTolerance = Duration.ofHours(2).plusSeconds(1)) }
        Reconciliation(edgeTolerance = Duration.ZERO)
        Reconciliation(edgeTolerance = Duration.ofHours(2))
    }

    @Test
    fun `formato de extrato invalido derruba o boot`() {
        shouldThrow<IllegalArgumentException> { StatementFormat(delimiter = "|") }
        shouldThrow<IllegalArgumentException> { StatementFormat(decimalSeparator = ";") }
        shouldThrow<IllegalArgumentException> { StatementFormat(occurredAtPattern = "yyyy-QQQQQQ-bad[") }
        shouldThrow<IllegalArgumentException> {
            StatementFormat(kind = "tipo", fixedKind = ProviderTransactionKind.PIX)
        }
        shouldThrow<IllegalArgumentException> { StatementFormat(rowFilterColumn = "Situacao") }
        shouldThrow<IllegalArgumentException> { StatementFormat(rowFilterValues = setOf("OK")) }
        shouldThrow<IllegalArgumentException> { StatementFormat(reference = "") }
    }

    @Test
    fun `nome de formato fora do padrao derruba o boot`() {
        shouldThrow<IllegalArgumentException> {
            Reconciliation(statementFormats = mapOf("Nome Ruim" to StatementFormat()))
        }
    }
}
