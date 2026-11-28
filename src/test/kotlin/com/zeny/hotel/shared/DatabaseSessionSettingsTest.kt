package com.zeny.hotel.shared

import com.zeny.hotel.testsupport.IntegrationTest
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import javax.sql.DataSource

/**
 * Parâmetros de partida das sessões do pool da aplicação (M8 E11, ARCHITECTURE §11): `lock_timeout` de 10 s e
 * `idle_in_transaction_session_timeout` de 60 s, para uma transação esquecida aberta não segurar trava nem a linha.
 */
@IntegrationTest
class DatabaseSessionSettingsTest(
    @Autowired private val dataSource: DataSource,
) {
    private fun show(setting: String): String =
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SHOW $setting").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    @Test
    fun `sessao do pool abre com os timeouts de lock e de transacao ociosa`() {
        show("lock_timeout") shouldBe "10s"
        show("idle_in_transaction_session_timeout") shouldBe "1min"
    }
}
