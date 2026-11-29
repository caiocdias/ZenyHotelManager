package com.zeny.hotel.testsupport

import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration

/**
 * Base dos testes de integração: contexto completo com o profile `local`, ligado ao PostgreSQL 18 e ao MinIO
 * ([MinioContainer]) do Testcontainers, a uma chave de cifragem e a chaves JWT sorteadas por JVM e ao administrador
 * inicial dos testes ([TestAdmin]). As classes com esta anotação e sem configuração extra compartilham o mesmo contexto
 * (cache do Spring); todas compartilham o mesmo container. O contexto é web (servlet simulado) e expõe um `MockMvc` com
 * a cadeia do Spring Security, para os testes de API. As métricas ficam ligadas como em produção
 * (`@AutoConfigureMetrics`), com o registro do Prometheus.
 *
 * As propriedades de teste acrescentam as migrações só de teste (`db/testmigration`) e adiam os jobs de reprocessamento
 * e de expurgo do outbox, o expurgo de anexos órfãos, a rotação de chaves dos documentos de hóspede, o horizonte do
 * inventário, a expiração das pré-reservas e o aviso do prazo de guarda dos achados, para que os testes os disparem
 * quando quiserem. Para autenticar uma requisição do `MockMvc` com um usuário de id conhecido, use [asUser].
 *
 * Os contextos `@IntegrationTest` compartilhados registram as etapas reais do fechamento do dia, inertes só pelo
 * `initial-delay PT24H` do job: nenhum teste no banco compartilhado pode **executar** o fechamento. Um
 * `POST /api/v1/end-of-day/runs` que a autorização recusa (403, sem criar execução) é permitido; quem precisa que o
 * fechamento rode usa `@EndOfDayIntegrationTest`.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@SpringBootTest(
    properties = [
        TEST_MIGRATIONS,
        RESUBMISSION_JOB_DEFERRED,
        OUTBOX_PURGE_DEFERRED,
        FILES_PURGE_DEFERRED,
        GUESTS_REKEY_DEFERRED,
        GUESTS_SENSITIVE_PURGE_DEFERRED,
        INVENTORY_HORIZON_DEFERRED,
        PROVISIONAL_EXPIRY_DEFERRED,
        FNRH_SEND_DEFERRED,
        PRINTING_MAINTENANCE_DEFERRED,
        LOST_FOUND_EXPIRY_DEFERRED,
    ],
)
@ActiveProfiles("local")
@AutoConfigureMockMvc
@AutoConfigureMetrics
@ContextConfiguration(
    initializers = [
        PostgresInitializer::class,
        TestEncryptionKeysInitializer::class,
        TestAuthInitializer::class,
        TestStorageInitializer::class,
    ],
)
annotation class IntegrationTest

/** Migrações de produção mais as tabelas de apoio usadas só pelos testes. */
const val TEST_MIGRATIONS = "spring.flyway.locations=classpath:db/migration,classpath:db/testmigration"

/** O job de reprocessamento só roda quando o teste o chama. */
const val RESUBMISSION_JOB_DEFERRED = "zeny.events.resubmission.initial-delay=PT24H"

/**
 * O expurgo das publicações concluídas só roda quando o teste o chama: um contexto em cache com o relógio
 * adiantado ([MutableClock]) apagaria, no banco compartilhado, as publicações que outro teste espera ver.
 */
const val OUTBOX_PURGE_DEFERRED = "zeny.events.purge.initial-delay=PT24H"

/**
 * O expurgo de anexos órfãos só roda quando o teste o chama: um contexto com o relógio adiantado
 * ([MutableClock]) apagaria, no banco compartilhado, os anexos que outro teste acabou de enviar.
 */
const val FILES_PURGE_DEFERRED = "zeny.files.orphan-purge.initial-delay=PT24H"

/**
 * A rotação de chaves dos documentos de hóspede só roda quando o teste a chama: os testes gravam de propósito
 * documentos com a chave anterior (e um com o número ilegível) e conferem o que acontece com eles.
 */
const val GUESTS_REKEY_DEFERRED = "zeny.guests.document-rekey.initial-delay=PT24H"

/**
 * O expurgo dos dados sensíveis da FNRH só roda quando o teste o chama: com o relógio adiantado ([MutableClock]) ele
 * apagaria, no banco compartilhado, os dados sensíveis que outro teste espera ler.
 */
const val GUESTS_SENSITIVE_PURGE_DEFERRED = "zeny.guests.sensitive-data-purge.initial-delay=PT24H"

/**
 * O job do horizonte do inventário só roda quando o teste o chama: ele refaz o total e o OOO de todos os tipos de UH do
 * banco compartilhado, e os testes do inventário conferem os contadores dos próprios tipos.
 */
const val INVENTORY_HORIZON_DEFERRED = "zeny.reservations.inventory-horizon.initial-delay=PT24H"

/**
 * A expiração das pré-reservas só roda quando o teste a chama: ela cancela todas as pré-reservas vencidas do banco
 * compartilhado, e um contexto com o relógio adiantado ([MutableClock]) cancelaria as de outros testes.
 */
const val PROVISIONAL_EXPIRY_DEFERRED = "zeny.reservations.provisional-expiry.initial-delay=PT24H"

/**
 * O job do envio à FNRH só roda quando o teste o chama: um job agendado enviaria, no banco compartilhado, as submissões
 * de outros testes e gastaria as respostas do WireMock global.
 */
const val FNRH_SEND_DEFERRED = "zeny.fnrh.submissions.initial-delay=PT24H"

/**
 * A manutenção da fila de impressão só roda quando o teste a chama: ela reenvia, expira e apaga jobs de todo o banco
 * compartilhado, e um contexto com o relógio adiantado ([MutableClock]) mexeria nos jobs de outros testes.
 */
const val PRINTING_MAINTENANCE_DEFERRED = "zeny.printing.maintenance-initial-delay=PT24H"

/**
 * O aviso do prazo de guarda dos achados só roda quando o teste o chama: ele marca e avisa todos os itens vencidos do
 * banco compartilhado, e o teste do job confere os avisos dos próprios itens.
 */
const val LOST_FOUND_EXPIRY_DEFERRED = "zeny.housekeeping.lost-found-expiry.initial-delay=PT24H"
