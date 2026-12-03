# notifications

Notificações internas (painel), preferências por tipo, tópico pessoal de tempo real, dispositivos de push e envio pelo FCM HTTP v1. Código em `src/main/kotlin/com/zeny/hotel/notifications`; API pública `NotificationsApi` e catálogo de tipos (`NotificationTypes.kt`) na raiz. Requisitos em `docs/SPEC.md` RF-NOT-01 e 02 e §8.2.18; integração em `docs/ARCHITECTURE.md` §12; configuração do FCM no `README.md` ("Notificações e push (FCM)").

## Lugar na arquitetura

- Camada **Plataforma**, `allowedDependencies = ["shared", "iam"]` (do `iam`, só a `IamApi`). Persistência por `JdbcClient` (`src/main/kotlin/com/zeny/hotel/notifications/infrastructure/JdbcNotifications.kt`).
- **O `notifications` nunca escuta eventos de módulos de negócio** (`docs/ARCHITECTURE.md` §3.1): quem gera o aviso chama `notify` no próprio caso de uso e passa a depender de `notifications`. Hoje: `billing`, `reservations`, `fnrh`, `housekeeping`, `maintenance`, `endofday` e `payments`. O `printing` **não** depende de `notifications` (sem alerta de falha de impressão, decisão do usuário).

## Como um módulo notifica

- Injete `NotificationsApi` e chame `notify(tipo, título, texto, NotificationRecipients(users = …, permissions = …, except = …))` **no caso de uso de escrita**. Roda na transação de quem chama: transação desfeita não notifica ninguém; painel e SSE recebem depois do commit; o push sai depois, assíncrono pelo outbox, e **uma falha do FCM nunca desfaz a transação de quem notificou**.
- **Destinatários**: os usuários dados (inexistente ou inativo é ignorado) e os usuários ativos que têm cada permissão como **efetiva no momento** (`IamApi.usersWithPermission`; o Administrador recebe todas), sem repetir e sem os de `except` (quem causou o aviso: o operador que fechou o próprio turno com diferença, quem liberou a UH).
- **Nunca ponha dado pessoal de hóspede no título ou no texto** (nome, documento, contato; espírito da RN-13, decisão do usuário em 2026-10-16). Eles vão ao painel e ao push, que passa pelo Google e aparece na tela de bloqueio. Use número da UH, código da reserva, número da tarefa ou da OS. Texto de provedor externo também fica fora (pode trazer dado pessoal ou segredo).
- Limites: título até 120, texto até 1000 caracteres (`src/main/kotlin/com/zeny/hotel/notifications/domain/Notification.kt:43`). Quem monta texto com lista variável trunca antes ("e mais N", como a distribuição da governança). Tipo fora do catálogo, permissão que nenhum módulo declara ou texto fora dos limites é `IllegalArgumentException` (erro de programação).
- **Alerta de falha de integração**: quando o aviso é consequência de um resultado que precisa ficar gravado mesmo se o aviso falhar, notifique **depois do commit, em transação própria** (`REQUIRES_NEW` dentro de `afterCommit`), e a falha do `notify` vai só para o log. Padrão em `src/main/kotlin/com/zeny/hotel/fnrh/application/FnrhSubmissionRecorder.kt:107` e `src/main/kotlin/com/zeny/hotel/payments/application/PaymentRequestAlerts.kt:18`. Custo aceito: o alerta pode se perder; o resultado segue visível no status e nas métricas.
- `notify` não checa permissão e é auditado (`notifications.notification.create`, sem título nem texto).

## Catálogo de tipos

- Tipo = `NotificationType(NotificationTypeCode("<módulo>.<nome-kebab>"), descrição, mandatory)` num `object : ModuleNotificationTypes`, publicado como bean numa `@Configuration` da `application` do módulo (como as permissões). O `NotificationTypeCatalog` recusa o boot com código fora do módulo, repetido ou módulo declarado duas vezes. **Código publicado não muda** (as preferências e notificações gravadas o citam).
- Os sete de RF-NOT-01 são do próprio `notifications` (`NotificationsTypes`, `src/main/kotlin/com/zeny/hotel/notifications/NotificationTypes.kt:66`), para uso pelos módulos: `task-assigned`, `room-released`, `inspection-rejected` (governança), `urgent-work-order` (manutenção), `low-stock` (ainda sem emissor), `integration-failure` (`fnrh`, `payments`) e `end-of-day-pending` (`endofday`).
- **Obrigatórios no painel**: `integration-failure` e `end-of-day-pending`. O usuário não desliga o painel deles (`422 NOTIFICATION_TYPE_MANDATORY`), mas pode desligar o push.
- **Tipo novo específico de um módulo é declarado pelo próprio módulo**, sem tocar em `NotificationTypes.kt`: `billing.cashier-shift-difference`, `reservations.reallocation-required`, `housekeeping.task-conflict`, `housekeeping.lost-found-expired`.
- **O `NotificationsApiTest` fixa a lista exata de tipos** (`src/test/kotlin/com/zeny/hotel/notifications/NotificationsApiTest.kt:318`): todo tipo novo, de qualquer módulo, entra nela, senão o build quebra.

## Preferências, painel e tempo real

- Preferência por usuário e tipo (`inApp`, `push`); sem linha, os dois ligados. Painel desligado: nada é criado para o tipo, nem push (salvo obrigatório). Push sem painel é inválido (`400 NOTIFICATION_PREFERENCE_INVALID`, repetido em `CHECK`). A preferência de push é conferida no `notify` e de novo no envio.
- `PUT /api/v1/notification-preferences` define só os tipos enviados (os outros ficam), sem `If-Match`.
- **Painel sem permissão** (decisão do usuário, 2026-10-16): cada um vê só as próprias; a de outro usuário responde `404 NOTIFICATION_NOT_FOUND`. Notificação nunca é apagada (não há expurgo).
- Tópico **pessoal** `notifications` (sem permissão): mensagem `notifications.notification` (`id`, `version`) ao criar e ao ler, sempre só para o destinatário.

## Dispositivos e envio

- `POST /api/v1/push-devices` registra o token do FCM na **sessão de dispositivo corrente**. Uma sessão e um token têm no máximo um dispositivo ativo: token novo na sessão, ou o mesmo token noutra sessão (de qualquer usuário: o aparelho trocou de mãos), desativa o anterior (`REPLACED`). Sessão revogada: `401`.
- O token é **cifrado** (`FieldCipher`); a unicidade usa o SHA-256 dele (`token_sha256`). Nunca volta pela API nem vai à trilha ou ao log.
- **Envio** (`src/main/kotlin/com/zeny/hotel/notifications/application/PushDispatch.kt`): o `notify` publica `NotificationPushRequested` (só o id) só com o push configurado, a preferência ligada e algum dispositivo ativo; sem credencial, nada vai ao outbox. O listener, por dispositivo: sessão que a `IamApi.activeSessionsOf` não devolve → desativa (`SESSION_ENDED`) sem enviar; já em `notifications.push_delivery` (*append-only*, gravado em transação própria) → pula; senão envia.
- Resultado: entregue → `DELIVERED`; token recusado → dispositivo `INVALID_TOKEN`, sem nova tentativa; falha temporária → segue para os outros e no fim lança `PushDeliveryPostponed`, a publicação fica `FAILED` e o outbox reenvia com backoff, **sem mandar de novo a quem já recebeu**.
- **FCM HTTP v1** (`src/main/kotlin/com/zeny/hotel/notifications/infrastructure/FcmPushGateway.kt`): cliente próprio com `RestClient` e Nimbus, sem SDK do Firebase (decisão H7 do usuário, 2026-10-16). Access token pelo grant `jwt-bearer` (JWT RS256 da conta de serviço), em cache até 1 min antes de vencer; um `401` no envio o descarta. Classificação: `UNREGISTERED`, `SENDER_ID_MISMATCH`, `INVALID_ARGUMENT` → token inválido; o resto (incluindo `PERMISSION_DENIED`, `THIRD_PARTY_AUTH_ERROR`, resposta sem JSON, rede) → temporário.
- Falha ao assinar a asserção (`JOSEException` ou `RuntimeException` da montagem) vira falha temporária, com só a cadeia de classes no log (`ExceptionClasses.chain`), nunca a mensagem nem material de chave (`FcmPushGateway.kt:308`). O `signerFactory` do construtor existe para o teste injetar a falha.
- Credencial ilegível derruba o boot sem mostrar a chave; vazia, o push fica desligado e só o painel funciona.

## Armadilhas

- **Notificação depende da permissão efetiva no momento do `notify`**: quem ganha a permissão depois não recebe avisos antigos. Para alerta que precisa chegar a alguém, escolha uma permissão que algum modelo de papel tenha.
- **Testes**: `NotificationsApiTest` e `NotificationsPushTest` compartilham o contexto `NotificationsTestConfiguration`, com o adaptador do FCM apontado para o WireMock (`FcmTestServer`) num bean `@Primary` de `PushGateway`. A conta de serviço de teste é gerada na JVM (nenhuma credencial no repositório). Permissão e tipo só de teste ficam em `src/test/kotlin/notificationsexample/`. `NotificationsPushDisabledTest` usa o contexto padrão, sem credencial. WireMock é dependência só de teste.
- O reenvio do push nos testes avança o `MutableClock` e roda o job do outbox; não use `Thread.sleep`.

## Pendências operacionais

- Criar o projeto Firebase do hotel e configurar `ZENY_FCM_CREDENTIALS` (passo a passo no `README.md`). Sem isso, só o painel e o SSE entregam; o adaptador do FCM só foi exercitado contra o WireMock, e a primeira entrega real fica para quando o projeto existir.
