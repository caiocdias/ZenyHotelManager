package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PaymentIntegrationCall
import com.zeny.hotel.payments.application.PaymentIntegrationLog
import com.zeny.hotel.payments.application.PaymentProviderLastFailure
import com.zeny.hotel.payments.application.ProviderIds
import com.zeny.hotel.payments.domain.PaymentIdentifiers
import com.zeny.hotel.shared.CardNumbers
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * O registro das chamadas aos provedores de pagamento (`payments.integration_call`, *append-only*, D10 da E01 do M7),
 * no modelo do registro da FNRH: gravado numa transação própria (`REQUIRES_NEW`), para ficar mesmo quando o chamador
 * desfaz a dele (a chamada ao provedor já aconteceu). Não guarda texto livre. Conta cada chamada em
 * `zeny.payments.provider.calls`.
 *
 * [record] nunca lança: um registro que falha não pode trocar o resultado do provedor, então só a classe da falha vai
 * ao log. A linha de log da chamada em si é escrita pelo adaptador.
 */
@Component
class JdbcPaymentIntegrationLog(
    private val jdbc: JdbcClient,
    private val clock: Clock,
    private val meters: MeterRegistry,
    transactionManager: PlatformTransactionManager,
) : PaymentIntegrationLog {
    private val ownTransaction =
        TransactionTemplate(transactionManager).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }

    override fun record(call: PaymentIntegrationCall) {
        try {
            meters
                .counter(
                    PaymentsMetrics.CALLS,
                    "provider",
                    call.provider.value,
                    "operation",
                    call.operation,
                    "outcome",
                    call.outcome,
                    "environment",
                    call.environment.name,
                ).increment()
            ownTransaction.executeWithoutResult { insert(call) }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            log.warn(
                "Pagamentos {} {}: o registro da chamada falhou ({})",
                call.provider,
                call.operation.take(MAX_LOGGED),
                e.javaClass.simpleName,
            )
        }
    }

    private fun insert(call: PaymentIntegrationCall) {
        jdbc
            .sql(
                """
                INSERT INTO payments.integration_call
                    (provider, operation, environment, outcome, http_status, duration_ms, correlation_ref, remote_ref,
                     occurred_at)
                VALUES (:provider, :operation, :environment, :outcome, :status, :duration, :correlation, :remote, :now)
                """.trimIndent(),
            ).param("provider", call.provider.value)
            .param("operation", call.operation)
            .param("environment", call.environment.name)
            .param("outcome", call.outcome)
            .param("status", call.httpStatus)
            .param("duration", call.durationMs)
            .param("correlation", call.correlationRef?.takeIf(CORRELATION_REF::matches))
            .param("remote", call.remoteRef?.takeIf { isRemoteRef(it, call.operation) })
            .param("now", clock.instant().atOffset(ZoneOffset.UTC))
            .update()
    }

    override fun lastSuccessAt(
        code: PaymentProviderCode,
        environment: PaymentProviderEnvironment,
    ): Instant? =
        jdbc
            .sql(
                "SELECT occurred_at FROM payments.integration_call " +
                    "WHERE provider = :provider AND environment = :environment AND outcome = 'SUCCESS' " +
                    "ORDER BY occurred_at DESC, id DESC LIMIT 1",
            ).param("provider", code.value)
            .param("environment", environment.name)
            .query { rs, _ -> checkNotNull(rs.instant(1)) }
            .optional()
            .orElse(null)

    override fun lastFailure(
        code: PaymentProviderCode,
        environment: PaymentProviderEnvironment,
    ): PaymentProviderLastFailure? =
        jdbc
            .sql(
                "SELECT occurred_at, outcome FROM payments.integration_call " +
                    "WHERE provider = :provider AND environment = :environment AND outcome <> 'SUCCESS' " +
                    "ORDER BY occurred_at DESC, id DESC LIMIT 1",
            ).param("provider", code.value)
            .param("environment", environment.name)
            .query { rs, _ -> PaymentProviderLastFailure(checkNotNull(rs.instant(1)), rs.getString(2)) }
            .optional()
            .orElse(null)

    private fun ResultSet.instant(column: Int): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private companion object {
        val log: Logger = LoggerFactory.getLogger(JdbcPaymentIntegrationLog::class.java)
        const val MAX_LOGGED = 40

        /** A nossa referência de correlação (um UUID, em geral): o que foge do formato vai como `NULL`. */
        val CORRELATION_REF = Regex("^[A-Za-z0-9._-]{1,100}$")

        /**
         * Os formatos que a tabela aceita: `txid`, `endToEndId`, id de devolução do servidor, `rtrId`, o id da order
         * do terminal (`ORD…`) e, só na chamada `refundOperation` (E24), o id do reembolso dela; em qualquer deles,
         * nunca um valor com cara de número de cartão.
         */
        fun isRemoteRef(
            value: String,
            operation: String,
        ): Boolean =
            (
                ProviderIds.isTxid(value) ||
                    PaymentIdentifiers.isEndToEndId(value) ||
                    ProviderIds.isServerReference(value) ||
                    ProviderIds.isReturnId(value) ||
                    ProviderIds.isOrderId(value) ||
                    (operation == REFUND_OPERATION && ProviderIds.isTerminalRefundId(value))
            ) &&
                !CardNumbers.looksLikeCardNumber(value)

        /** A chamada do reembolso da order (o nome do `FakePspPaymentProvider` e do `CHECK` da tabela). */
        const val REFUND_OPERATION = "refundOperation"
    }
}
