package com.zeny.hotel.payments

import com.zeny.hotel.payments.domain.ConfirmationDiscrepancyKind
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Os tipos de divergência que seguram uma intenção pendente (`ConfirmationDiscrepancyKind.HOLDING_PENDING`) repetidos
 * em SQL na seleção do job (`dueChecks`) e no aviso do webhook (`markRequested`) do `PixChargePersistence`: a lista
 * de cada consulta é a mesma do Kotlin, para que uma intenção segurada nunca seja consultada nem vencida por um lado
 * e não pelo outro.
 */
class PixHoldingDiscrepancySqlTest {
    @Test
    fun `every holding kind list in the pix charge SQL equals HOLDING_PENDING`() {
        val source = Files.readString(Path.of(PERSISTENCE))
        val lists =
            HOLDING_IN
                .findAll(source)
                .map { match -> kindsOf(match.groupValues[1]) }
                .toList()

        lists shouldHaveSize 2
        val expected = ConfirmationDiscrepancyKind.HOLDING_PENDING.map { it.name }.toSet()
        lists.forEachIndexed { index, kinds -> withClue("lista $index") { kinds shouldBe expected } }
    }

    private fun kindsOf(list: String): Set<String> =
        list
            .split(",")
            .map { it.trim().trim('\'') }
            .toSet()

    private companion object {
        const val PERSISTENCE =
            "src/main/kotlin/com/zeny/hotel/payments/infrastructure/PixChargePersistence.kt"
        val HOLDING_IN = Regex("""h\.kind\s+IN\s*\(([^)]*)\)""")
    }
}
