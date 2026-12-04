package com.zeny.hotel.testsupport

import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.datasource.DelegatingDataSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import javax.sql.DataSource

/**
 * Contador de comandos JDBC por thread (E33 do M7), para provar que uma leitura não faz uma consulta por linha: dentro
 * de [QueryCount.count], cada `prepareStatement`, `prepareCall` ou `createStatement` de uma conexão do `DataSource`
 * da aplicação conta um. Fora dele, nada conta e nada muda. Só existe no contexto que importa [QueryCountConfiguration]
 * (um contexto próprio, para não embrulhar o `DataSource` dos outros testes).
 */
object QueryCount {
    private val counter = ThreadLocal<IntArray?>()

    /** Roda [block] na thread do teste e devolve o resultado com quantos comandos ele preparou. */
    fun <T> count(block: () -> T): Pair<T, Int> {
        val statements = IntArray(1)
        counter.set(statements)
        try {
            return block() to statements[0]
        } finally {
            counter.remove()
        }
    }

    internal fun record() {
        counter.get()?.let { it[0]++ }
    }
}

/** Embrulha o `DataSource` da aplicação no contador de [QueryCount]. */
@TestConfiguration(proxyBeanMethods = false)
class QueryCountConfiguration {
    @Bean
    fun queryCountDataSourcePostProcessor(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any = if (bean is DataSource && bean !is CountingDataSource) CountingDataSource(bean) else bean
        }
}

/** O `DataSource` cujas conexões contam os comandos preparados (o Boot desembrulha o `DelegatingDataSource`). */
private class CountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    override fun getConnection(): Connection = counting(super.getConnection())

    override fun getConnection(
        username: String,
        password: String,
    ): Connection = counting(super.getConnection(username, password))

    private fun counting(connection: Connection): Connection =
        Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name in STATEMENTS) QueryCount.record()
            try {
                method.invoke(connection, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection

    private companion object {
        val STATEMENTS = setOf("prepareStatement", "prepareCall", "createStatement")
    }
}
