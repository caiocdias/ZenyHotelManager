package com.zeny.hotel.payments.infrastructure

import com.zeny.hotel.payments.PaymentProviderCode
import com.zeny.hotel.payments.PaymentProviderEnvironment
import com.zeny.hotel.payments.application.PixWebhooks
import com.zeny.hotel.payments.application.ProviderTransactionKind
import com.zeny.hotel.payments.domain.PaymentRetryPolicy
import com.zeny.hotel.payments.infrastructure.itau.ItauProperties
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.URI
import java.time.Duration
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Parâmetros dos pagamentos integrados (`zeny.payments`, D6, D8 e D9 da E01 do M7).
 *
 * - [allowFakeProvider]: a trava do provedor falso (`FAKE_PSP`); sem ela, o bean dele não existe. Os perfis `local` e
 *   `prod` trazem `false`; só o ambiente do gate e os testes ligam.
 * - [pixProvider] e [cardProvider]: o código do provedor escolhido para as cobranças Pix e para o cartão integrado,
 *   que valem só para as operações novas. Vazios: nenhum.
 * - [providers]: a URL de cada ambiente e os prazos de cada provedor integrado, pela chave do código em minúsculas e
 *   com hífen (`zeny.payments.providers.fake-psp.homologation-url`). As URLs ficam aqui, e não na configuração
 *   gravada, para a credencial nunca ir a um host escolhido pelo usuário.
 * - [requests]: o envio dos pedidos ao provedor (E14), com os padrões da FNRH.
 * - [pix]: a verificação das cobranças Pix (E02): a janela do aviso tardio, a margem da expiração, o polling e o job.
 * - [refunds]: a verificação das devoluções (E16): o prazo da devolução nunca enviada e o job.
 * - [tef]: o cartão no terminal TEF (E03): se o pedido novo está ligado, a validade padrão da intenção e o job que
 *   vence a intenção que passou da validade.
 * - [smartPos]: o cartão no terminal Smart POS pelo provedor (E18): os terminais por apelido, a validade padrão da
 *   intenção, as margens da expiração e o job de verificação.
 * - [cardTokens]: o token de cartão para garantia (E20): a retenção depois da validade e depois do fim do dono, e o
 *   job do expurgo.
 * - [reconciliation]: a conciliação de pagamentos (E05): os formatos de extrato CSV, a tolerância da borda do período
 *   e o prazo da leitura pela porta.
 */
@ConfigurationProperties("zeny.payments")
data class PaymentsProperties(
    val allowFakeProvider: Boolean = false,
    val pixProvider: String? = null,
    val cardProvider: String? = null,
    val providers: Map<String, Provider> = emptyMap(),
    val requests: Requests = Requests(),
    val pix: Pix = Pix(),
    val refunds: Refunds = Refunds(),
    val tef: Tef = Tef(),
    val smartPos: SmartPos = SmartPos(),
    val cardTokens: CardTokenSettings = CardTokenSettings(),
    val reconciliation: Reconciliation = Reconciliation(),
) {
    /**
     * A conciliação de pagamentos (`zeny.payments.reconciliation`, D2 a D4 da E05 do M7): [statementFormats] são os
     * formatos de extrato CSV pelo nome (`[a-z][a-z0-9-]{0,31}`; o `default` sempre existe); [edgeTolerance] estende a
     * janela do período nos dois lados para casar o que cruza a virada do dia, de zero a 2 horas; [readDeadline] é o
     * prazo total da leitura pela porta, somando as páginas, de 5 segundos a 5 minutos. Valores fora disso derrubam
     * o boot.
     */
    data class Reconciliation(
        val statementFormats: Map<String, StatementFormat> = mapOf(DEFAULT_FORMAT to StatementFormat()),
        val edgeTolerance: Duration = DEFAULT_EDGE_TOLERANCE,
        val readDeadline: Duration = DEFAULT_READ_DEADLINE,
        val daily: Daily = Daily(),
    ) {
        /**
         * O job diário opcional (`zeny.payments.reconciliation.daily`, D10): [enabled] liga (padrão desligado); [time]
         * é a hora local do hotel a partir da qual ele concilia o dia anterior; [interval] e [initialDelay] são a
         * cadência do gatilho (de 1 minuto a 1 hora).
         */
        data class Daily(
            val enabled: Boolean = false,
            val time: LocalTime = DEFAULT_TIME,
            val interval: Duration = DEFAULT_INTERVAL,
            val initialDelay: Duration = DEFAULT_INITIAL_DELAY,
        ) {
            init {
                require(interval in MIN_INTERVAL..MAX_INTERVAL) {
                    "zeny.payments.reconciliation.daily.interval vai de PT1M a PT1H"
                }
            }

            private companion object {
                val DEFAULT_TIME: LocalTime = LocalTime.parse("06:30")
                val DEFAULT_INTERVAL: Duration = Duration.ofMinutes(15)
                val DEFAULT_INITIAL_DELAY: Duration = Duration.ofMinutes(5)
                val MIN_INTERVAL: Duration = Duration.ofMinutes(1)
                val MAX_INTERVAL: Duration = Duration.ofHours(1)
            }
        }

        init {
            require(edgeTolerance in Duration.ZERO..MAX_EDGE_TOLERANCE) {
                "zeny.payments.reconciliation.edge-tolerance vai de PT0S a PT2H"
            }
            require(readDeadline in MIN_READ_DEADLINE..MAX_READ_DEADLINE) {
                "zeny.payments.reconciliation.read-deadline vai de PT5S a PT5M"
            }
            require(DEFAULT_FORMAT in statementFormats) {
                "zeny.payments.reconciliation.statement-formats precisa do formato $DEFAULT_FORMAT"
            }
            statementFormats.keys.forEach {
                require(FORMAT_NAME.matches(it)) {
                    "zeny.payments.reconciliation.statement-formats: nome de formato fora do padrão"
                }
            }
        }

        companion object {
            const val DEFAULT_FORMAT = "default"
            private val FORMAT_NAME = Regex("^[a-z][a-z0-9-]{0,31}$")
            private val DEFAULT_EDGE_TOLERANCE: Duration = Duration.ofMinutes(15)
            private val MAX_EDGE_TOLERANCE: Duration = Duration.ofHours(2)
            private val DEFAULT_READ_DEADLINE: Duration = Duration.ofSeconds(60)
            private val MIN_READ_DEADLINE: Duration = Duration.ofSeconds(5)
            private val MAX_READ_DEADLINE: Duration = Duration.ofMinutes(5)
        }
    }

    /**
     * Um formato de extrato CSV (`zeny.payments.reconciliation.statement-formats.<nome>`, D3 da E05 do M7): o
     * [delimiter] (`,` ou `;`), o cabeçalho obrigatório e as colunas pelo nome nele. O tipo vem da coluna [kind]
     * (padrão `kind`) ou do [fixedKind] (nunca os dois); [reference], [amount] e [occurredAt] são obrigatórias e
     * [ourReference], [terminal] e [authorization] opcionais. [decimalSeparator] é `.` ou `,` (sem separador de
     * milhar). [occurredAtPattern] é um `DateTimeFormatter`; sem ele, o horário é ISO-8601 com deslocamento; um padrão
     * sem deslocamento é lido no fuso do hotel. O filtro de linhas ([rowFilterColumn] e [rowFilterValues], só juntos)
     * deixa fora do escopo a linha cujo valor na coluna não está na lista.
     */
    data class StatementFormat(
        val delimiter: String = ",",
        val kind: String? = null,
        val fixedKind: ProviderTransactionKind? = null,
        val reference: String = "reference",
        val amount: String = "amount",
        val occurredAt: String = "occurredAt",
        val ourReference: String? = null,
        val terminal: String? = null,
        val authorization: String? = null,
        val decimalSeparator: String = ".",
        val occurredAtPattern: String? = null,
        val rowFilterColumn: String? = null,
        val rowFilterValues: Set<String> = emptySet(),
    ) {
        init {
            require(delimiter == "," || delimiter == ";") { "statement-formats: delimiter é , ou ;" }
            require(decimalSeparator == "." || decimalSeparator == ",") {
                "statement-formats: decimal-separator é . ou ,"
            }
            require(!(delimiter == "," && decimalSeparator == ",")) {
                "statement-formats: delimiter e decimal-separator não podem ser , ao mesmo tempo"
            }
            require(kind == null || fixedKind == null) { "statement-formats: kind e fixed-kind são excludentes" }
            require(
                listOfNotNull(kindColumn, reference, amount, occurredAt, ourReference, terminal, authorization)
                    .all { it.isNotBlank() && delimiter !in it },
            ) { "statement-formats: nome de coluna inválido" }
            require((rowFilterColumn == null) == rowFilterValues.isEmpty()) {
                "statement-formats: row-filter-column e row-filter-values vêm juntos"
            }
            require(rowFilterColumn == null || rowFilterColumn.isNotBlank()) {
                "statement-formats: row-filter-column vazio"
            }
            requireNotNull(timeFormatter) { "statement-formats: occurred-at-pattern inválido" }
        }

        /** A coluna do tipo, ou `null` com [fixedKind]. */
        val kindColumn: String? get() = if (fixedKind == null) kind ?: "kind" else null

        /** O formatador do horário; `null` só se o padrão for inválido (o boot recusa). */
        val timeFormatter: DateTimeFormatter?
            get() =
                if (occurredAtPattern == null) {
                    DateTimeFormatter.ISO_OFFSET_DATE_TIME
                } else {
                    runCatching { DateTimeFormatter.ofPattern(occurredAtPattern) }.getOrNull()
                }
    }

    /**
     * O token de cartão para garantia (`zeny.payments.card-tokens`, D3 da E20 do M7): [retention] é quanto o token
     * ativo fica depois do fim da validade do cartão (o fim do mês, no fuso do hotel) antes de ser expurgado (o teto da
     * retenção, LGPD); [retentionAfterEnd] é quanto ele fica depois do fim do dono (a reserva cancelada, encerrada ou
     * no-show: a janela da multa de no-show e do chargeback), o prazo pela finalidade; e [purge] é o agendamento do
     * job `payments-card-token-purge`.
     */
    data class CardTokenSettings(
        val retention: Duration = Duration.ofDays(DEFAULT_CARD_TOKEN_RETENTION_DAYS),
        val retentionAfterEnd: Duration = Duration.ofDays(DEFAULT_CARD_TOKEN_RETENTION_DAYS),
        val purge: CardTokenPurge = CardTokenPurge(),
    ) {
        init {
            require(!retention.isNegative) { "zeny.payments.card-tokens.retention não pode ser negativo" }
            require(!retentionAfterEnd.isNegative) {
                "zeny.payments.card-tokens.retention-after-end não pode ser negativo"
            }
        }
    }

    /**
     * O job `payments-card-token-purge` (`zeny.payments.card-tokens.purge`, D3 da E20 do M7): roda a cada [interval],
     * depois de [initialDelay], com até [batchSize] tokens por rodada, os de teto mais antigo primeiro.
     */
    data class CardTokenPurge(
        val interval: Duration = Duration.ofHours(1),
        val initialDelay: Duration = DEFAULT_CARD_TOKEN_PURGE_DELAY,
        val batchSize: Int = 50,
    ) {
        // Recusa no boot o lote que desligaria o expurgo em silêncio.
        init {
            require(batchSize > 0) { "zeny.payments.card-tokens.purge.batch-size precisa ser positivo" }
        }
    }

    /**
     * O cartão no terminal Smart POS (`zeny.payments.smart-pos`, D1, D2, D6 e D8 da E18 do M7).
     *
     * - [terminals]: o apelido de cada terminal (o que o cliente escolhe e a `card_transaction` grava;
     *   `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos no total, como o `terminal_id` do M3) para o id dele no
     *   adquirente (`^[A-Za-z0-9_-]{1,64}$`; pode passar de 32 caracteres e de 12 dígitos). Vazio por
     *   padrão: nenhum terminal. Um apelido com `_` usa colchetes na chave (`terminals.[POS_1]`), porque o Spring
     *   tira o `_` de uma chave de mapa. Por variável de ambiente (`ZENY_PAYMENTS_SMARTPOS_TERMINALS_POS1`) o Spring
     *   minuscula a chave, e o apelido minúsculo derruba o boot (falha fechada, fora do formato): configure os
     *   terminais pelo arquivo ou por `SPRING_APPLICATION_JSON`.
     * - [intentValidity]: a validade padrão da intenção, de 1 a 60 minutos (e a janela padrão do pedido da
     *   pré-autorização, E23).
     * - [preAuthorizationValidity]: a validade da pré-autorização aprovada no terminal (E23), de 1 a 30 dias, contada
     *   do instante da aprovação.
     * - [expiryGrace]: a margem depois da validade antes de vencer a intenção que a consulta diz sem pagamento.
     * - [lateNoticeWindow]: até quanto depois do vencimento o job segue consultando a intenção vencida cuja última
     *   order vista não era final (o aprovado tardio).
     * - [pollingEnabled]: com `true`, o job verifica todas as intenções pendentes pela cadência; com `false`, só as
     *   avisadas, as vencidas e as do aprovado tardio.
     * - [checks]: o agendamento e o lote do job `payments-terminal-checks`.
     */
    data class SmartPos(
        val terminals: Map<String, String> = emptyMap(),
        val intentValidity: Duration = DEFAULT_SMART_POS_VALIDITY,
        val preAuthorizationValidity: Duration = DEFAULT_SMART_POS_PRE_AUTHORIZATION_VALIDITY,
        val expiryGrace: Duration = Duration.ofMinutes(2),
        val lateNoticeWindow: Duration = Duration.ofDays(1),
        val pollingEnabled: Boolean = true,
        val checks: Checks = Checks(interval = POLL_INTERVAL, initialDelay = POLL_INTERVAL),
    ) {
        init {
            terminals.forEach { (alias, remoteId) ->
                require(isTerminalAlias(alias)) { "zeny.payments.smart-pos.terminals: apelido fora do formato" }
                require(REMOTE_TERMINAL_ID.matches(remoteId)) {
                    "zeny.payments.smart-pos.terminals: id do terminal no adquirente fora do formato"
                }
            }
            require(intentValidity in MIN_TEF_VALIDITY..MAX_TEF_VALIDITY) {
                "zeny.payments.smart-pos.intent-validity vai de 1 a 60 minutos"
            }
            require(preAuthorizationValidity in MIN_PRE_AUTHORIZATION_VALIDITY..MAX_PRE_AUTHORIZATION_VALIDITY) {
                "zeny.payments.smart-pos.pre-authorization-validity vai de 1 a 30 dias"
            }
            require(!expiryGrace.isNegative) { "zeny.payments.smart-pos.expiry-grace não pode ser negativo" }
            require(!lateNoticeWindow.isNegative) {
                "zeny.payments.smart-pos.late-notice-window não pode ser negativo"
            }
        }

        companion object {
            private val ALIAS = Regex("^[A-Z0-9_-]{1,32}$")
            private val REMOTE_TERMINAL_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
            private const val MAX_ALIAS_DIGITS = 12
            private val DEFAULT_SMART_POS_VALIDITY: Duration = Duration.ofMinutes(5)
            private val DEFAULT_SMART_POS_PRE_AUTHORIZATION_VALIDITY: Duration = Duration.ofDays(7)
            private val POLL_INTERVAL: Duration = Duration.ofSeconds(30)

            /** Se [value] é um apelido de terminal: `^[A-Z0-9_-]{1,32}$` com no máximo 12 dígitos no total. */
            fun isTerminalAlias(value: String): Boolean =
                ALIAS.matches(value) && value.count { it in '0'..'9' } <= MAX_ALIAS_DIGITS
        }
    }

    /**
     * O cartão no terminal TEF (`zeny.payments.tef`, D3 da E03 do M7): [enabled] liga o pedido de cartão novo (a
     * intenção já criada segue aceitando o reporte até vencer, RF-PAG-06) e [intentValidity] é a validade padrão da
     * intenção, de 1 a 60 minutos (a mesma faixa que quem pede pode escolher). [preAuthorizationValidity] é a validade
     * da pré-autorização aprovada (E19), de 1 a 30 dias. O [expiry] é o agendamento do job
     * `payments-tef-expiry`, que vence a intenção TEF depois da validade, sem consulta (o TEF não tem provedor).
     */
    data class Tef(
        val enabled: Boolean = false,
        val intentValidity: Duration = DEFAULT_TEF_VALIDITY,
        val preAuthorizationValidity: Duration = DEFAULT_PRE_AUTHORIZATION_VALIDITY,
        val expiry: Expiry = Expiry(),
    ) {
        init {
            require(intentValidity in MIN_TEF_VALIDITY..MAX_TEF_VALIDITY) {
                "zeny.payments.tef.intent-validity vai de 1 a 60 minutos"
            }
            require(preAuthorizationValidity in MIN_PRE_AUTHORIZATION_VALIDITY..MAX_PRE_AUTHORIZATION_VALIDITY) {
                "zeny.payments.tef.pre-authorization-validity vai de 1 a 30 dias"
            }
        }
    }

    /**
     * O job `payments-tef-expiry` (`zeny.payments.tef.expiry`, D3 da E03 do M7): roda a cada [interval], depois de
     * [initialDelay], com até [batchSize] intenções por rodada, as mais vencidas primeiro.
     */
    data class Expiry(
        val interval: Duration = Duration.ofMinutes(1),
        val initialDelay: Duration = Duration.ofMinutes(1),
        val batchSize: Int = 50,
    ) {
        // Recusa no boot o lote que desligaria a expiração em silêncio.
        init {
            require(batchSize > 0) { "zeny.payments.tef.expiry.batch-size precisa ser positivo" }
        }
    }

    /**
     * A verificação das cobranças Pix (`zeny.payments.pix`, D4 a D6 da E02 do M7).
     *
     * - [lateNoticeWindow]: o aviso do webhook de uma cobrança já `EXPIRED` há no máximo isso ainda dispara a consulta
     *   (paga no provedor, vira a divergência `PAID_AFTER_EXPIRY`); mais velho, é ignorado, e o job limpa o aviso sem
     *   consultar.
     * - [expiryGrace]: a margem depois da validade antes de vencer uma cobrança que a consulta diz sem pagamento (o
     *   relógio do provedor e o do servidor não batem ao segundo).
     * - [pollingEnabled]: com `true`, o job `payments-pix-checks` verifica todas as cobranças pendentes pela cadência;
     *   com `false`, só as avisadas pelo webhook e as vencidas.
     * - [minCheckDelay]: o piso da cadência de cada cobrança, da primeira verificação e das seguintes (padrão 30 s, de
     *   5 s a 5 min). Um PSP confirmado só por polling, sem webhook (o `ITAU`, E09), pede um piso menor, com o
     *   [checks] `interval` no mesmo valor.
     * - [checks]: o agendamento e o lote do job.
     */
    data class Pix(
        val lateNoticeWindow: Duration = Duration.ofDays(1),
        val expiryGrace: Duration = Duration.ofMinutes(2),
        val pollingEnabled: Boolean = true,
        val minCheckDelay: Duration = DEFAULT_MIN_CHECK_DELAY,
        val checks: Checks = Checks(),
    ) {
        init {
            require(!lateNoticeWindow.isNegative) { "zeny.payments.pix.late-notice-window não pode ser negativo" }
            require(!expiryGrace.isNegative) { "zeny.payments.pix.expiry-grace não pode ser negativo" }
            require(minCheckDelay in MIN_CHECK_DELAY_FLOOR..MIN_CHECK_DELAY_CEILING) {
                "zeny.payments.pix.min-check-delay vai de PT5S a PT5M"
            }
        }

        private companion object {
            val DEFAULT_MIN_CHECK_DELAY: Duration = Duration.ofSeconds(30)
            val MIN_CHECK_DELAY_FLOOR: Duration = Duration.ofSeconds(5)
            val MIN_CHECK_DELAY_CEILING: Duration = Duration.ofMinutes(5)
        }
    }

    /**
     * A verificação das devoluções (`zeny.payments.refunds`, D4 e D5 da E16 do M7).
     *
     * - [unsentTimeout]: depois disso, a devolução cujo pedido ao provedor nunca saiu (sem marca, provedor sem conexão)
     *   é recusada sem consulta, com `REQUEST_NOT_SENT`.
     * - [checks]: o agendamento e o lote do job `payments-refund-checks`, os mesmos parâmetros do `pix.checks`.
     */
    data class Refunds(
        val unsentTimeout: Duration = DEFAULT_UNSENT_TIMEOUT,
        val checks: Checks = Checks(),
    ) {
        init {
            require(unsentTimeout.isPositive) { "zeny.payments.refunds.unsent-timeout precisa ser positivo" }
        }
    }

    /**
     * O job `payments-pix-checks` (`zeny.payments.pix.checks`, D6 da E02 do M7): roda a cada [interval], depois de
     * [initialDelay], com até [batchSize] cobranças por rodada, as mais atrasadas primeiro.
     */
    data class Checks(
        val interval: Duration = Duration.ofMinutes(1),
        val initialDelay: Duration = Duration.ofMinutes(1),
        val batchSize: Int = 50,
    ) {
        // Recusa no boot o lote que desligaria a verificação em silêncio.
        init {
            require(batchSize > 0) { "zeny.payments.*.checks.batch-size precisa ser positivo" }
        }
    }

    /**
     * O envio dos pedidos ao provedor (`zeny.payments.requests`, D2 a D4 e D8 da E14 do M7): o job
     * `payments-requests-send` roda a cada [interval], depois de [initialDelay], com até [batchSize] pedidos por
     * rodada; a falha temporária espera `initialBackoff × 2^(n−1)` até [maxBackoff], e a [maxAttempts]-ésima vira
     * `FAILED`. O prazo de uma tomada é `connect-timeout + read-timeout` do provedor mais a [claimMargin].
     */
    data class Requests(
        val interval: Duration = Duration.ofMinutes(1),
        val initialDelay: Duration = Duration.ofMinutes(1),
        val batchSize: Int = 50,
        val maxAttempts: Int = 8,
        val initialBackoff: Duration = Duration.ofMinutes(1),
        val maxBackoff: Duration = Duration.ofHours(1),
        val claimMargin: Duration = DEFAULT_CLAIM_MARGIN,
    ) {
        // Recusa no boot o que quebraria a garantia da tomada (margem negativa encurta o prazo) ou desligaria o envio
        // em silêncio (lote ou tentativas não positivos).
        init {
            require(!claimMargin.isNegative) { "zeny.payments.requests.claim-margin não pode ser negativo" }
            require(batchSize > 0) { "zeny.payments.requests.batch-size precisa ser positivo" }
            require(maxAttempts > 0) { "zeny.payments.requests.max-attempts precisa ser positivo" }
            require(initialBackoff.isPositive) { "zeny.payments.requests.initial-backoff precisa ser positivo" }
            require(maxBackoff >= initialBackoff) {
                "zeny.payments.requests.max-backoff precisa ser ao menos o initial-backoff"
            }
        }
    }

    /** Os endereços e os prazos de um provedor. Uma URL ausente deixa o provedor sem conexão naquele ambiente. */
    data class Provider(
        val homologationUrl: URI? = null,
        val productionUrl: URI? = null,
        val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        val readTimeout: Duration = DEFAULT_READ_TIMEOUT,
    ) {
        fun url(environment: PaymentProviderEnvironment): URI? =
            when (environment) {
                PaymentProviderEnvironment.HOMOLOGATION -> homologationUrl
                PaymentProviderEnvironment.PRODUCTION -> productionUrl
            }
    }

    /**
     * Os parâmetros do provedor. A chave casa sem diferenciar maiúsculas nem separadores, porque o Spring tira o `_`
     * de uma chave de mapa fora de colchetes: `fake-psp`, `[FAKE_PSP]` e `fakepsp` valem para o `FAKE_PSP`.
     */
    fun provider(code: PaymentProviderCode): Provider? {
        val wanted = normalized(code.value)
        return providers.entries.firstOrNull { normalized(it.key) == wanted }?.value
    }

    private fun normalized(key: String) = key.lowercase().filter { it.isLetterOrDigit() }

    companion object {
        private val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val DEFAULT_READ_TIMEOUT: Duration = Duration.ofSeconds(20)
        private val DEFAULT_CLAIM_MARGIN: Duration = Duration.ofSeconds(10)
        private val DEFAULT_UNSENT_TIMEOUT: Duration = Duration.ofHours(24)
        private val DEFAULT_TEF_VALIDITY: Duration = Duration.ofMinutes(15)
        private const val DEFAULT_CARD_TOKEN_RETENTION_DAYS = 30L
        private val DEFAULT_CARD_TOKEN_PURGE_DELAY: Duration = Duration.ofMinutes(5)

        /** A faixa da validade de uma intenção TEF: de 1 a 60 minutos. */
        val MIN_TEF_VALIDITY: Duration = Duration.ofMinutes(1)
        val MAX_TEF_VALIDITY: Duration = Duration.ofMinutes(60)

        /** A faixa da validade da pré-autorização TEF aprovada: de 1 a 30 dias (padrão 7). */
        val MIN_PRE_AUTHORIZATION_VALIDITY: Duration = Duration.ofDays(1)
        val MAX_PRE_AUTHORIZATION_VALIDITY: Duration = Duration.ofDays(30)
        private val DEFAULT_PRE_AUTHORIZATION_VALIDITY: Duration = Duration.ofDays(7)
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentsProperties::class, ItauProperties::class)
class PaymentsConfiguration {
    /** A política de retry dos pedidos ao provedor, de `zeny.payments.requests`. */
    @Bean
    fun paymentRetryPolicy(properties: PaymentsProperties): PaymentRetryPolicy =
        with(properties.requests) { PaymentRetryPolicy(maxAttempts, initialBackoff, maxBackoff) }

    /**
     * Onde rodam as verificações que os webhooks do Pix (D5 da E02 do M7) e do terminal (D1 da E22) disparam:
     * [PIX_CHECK_THREADS] threads e fila de [PIX_CHECK_QUEUE], as mesmas para os dois (uma rajada de um empurra o
     * outro para o job); o excedente é recusado (`RejectedExecutionException`), e o [PixWebhooks] ou o
     * [com.zeny.hotel.payments.application.TerminalWebhooks] o deixa marcado para o job. Bean com
     * `defaultCandidate = false` (convenção da ARCHITECTURE §13, como o `endOfDayExecutor`): um `Executor` comum no
     * contexto tiraria o `applicationTaskExecutor` dos ouvintes assíncronos do Modulith. Quem o usa
     * pede pelo nome. As threads não herdam o contexto de segurança de quem enfileira: o que a verificação grava é do
     * ator sistema.
     */
    @Bean(name = [PixWebhooks.CHECKS_EXECUTOR], defaultCandidate = false, destroyMethod = "close")
    fun paymentsPixChecksExecutor(): Executor =
        ThreadPoolExecutor(
            PIX_CHECK_THREADS,
            PIX_CHECK_THREADS,
            0,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(PIX_CHECK_QUEUE),
            Thread
                .ofPlatform()
                .daemon()
                .name("payments-pix-check-", 0)
                .factory(),
            ThreadPoolExecutor.AbortPolicy(),
        )

    private companion object {
        const val PIX_CHECK_THREADS = 2
        const val PIX_CHECK_QUEUE = 50
    }
}
