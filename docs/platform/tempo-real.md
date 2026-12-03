# Tempo real (SSE)

Canal `GET /api/v1/stream`, que avisa os clientes de que um registro mudou, por tópico, com filtro de permissão e escopo. A API pública fica em `src/main/kotlin/com/zeny/hotel/shared/Realtime.kt`; a implementação, em `shared/application/realtime/` (`RealtimeHub`, `RealtimeHistory`, `StreamService`) e `src/main/kotlin/com/zeny/hotel/shared/web/StreamController.kt`. O desenho (payload mínimo, buffer em memória, instância única, segundo SSE do agente de impressão) está em `docs/ARCHITECTURE.md` §10 (D10, RNF-04).

## Registrar um tópico

- O módulo declara, na raiz do pacote, `RealtimeTopic("<nome>", XPermissions.Y_READ)` num objeto `XRealtime` (modelo `src/main/kotlin/com/zeny/hotel/rooms/RoomsRealtime.kt`) e o publica como bean numa `@Configuration` de `application` (`@Bean fun xRealtimeTopic(): RealtimeTopic = XRealtime.TOPIC`).
- Nome: minúsculas, dígitos e hífen, começando por letra, até 40 caracteres (`src/main/kotlin/com/zeny/hotel/shared/Realtime.kt:32`). O boot recusa nome repetido ou permissão que nenhum `ModulePermissions` declara.
- A permissão é a de **leitura** do recurso: quem se inscreve precisa dela, e o escopo dela (`ALL` ou `OWN`) decide o que recebe. Quem não tem a permissão não recebe o tópico, e lê o que precisa por outro caminho (a camareira não tem `housekeeping.tasks.read` e lê as próprias tarefas pela fonte offline).
- **Tópico pessoal:** `RealtimeTopic("<nome>")`, sem permissão. Qualquer usuário autenticado se inscreve e recebe só as mensagens de que é dono, como com `OWN`; publique sempre com `owners`. O único é `notifications`.
- Declare os `type` das mensagens como constantes no mesmo objeto (`<módulo>.<recurso>` em kebab-case, `rooms.room-status`). Um `type` publicado não muda; registre os novos na lista da ARCHITECTURE §10.
- Tópicos registrados hoje: `rooms` (`rooms.status.read`), `notifications` (pessoal), `end-of-day` (`endofday.runs.read`) e `housekeeping` (`housekeeping.tasks.read`). Os nomes `tasks`, `tabs` e `production` do exemplo da §10 ainda não existem: inscrever-se neles dá `400 UNKNOWN_STREAM_TOPIC`.

## Publicar

- Injete `RealtimePublisher` e chame `publish(topic, RealtimeMessage(type, id, version, owners))` **dentro da transação de escrita** do caso de uso que mudou o registro (`src/main/kotlin/com/zeny/hotel/shared/Realtime.kt:70`). A mensagem só sai no `afterCommit`; uma transação desfeita não envia nada. Fora de uma transação de escrita, `IllegalStateException`; tópico não registrado, `IllegalArgumentException`.
- **Não é o outbox:** o buffer é em memória e se perde no reinício (os clientes recebem `reset` e recarregam). Não use o canal para nada que precise de entrega garantida; o cliente sempre pode reconstruir o estado pela API.
- `version` é a versão do registro **depois** da mudança (o `ETag` dele): o cliente descarta a mensagem mais velha que o que já tem.
- `owners` (os `UserId` donos do registro) serve só ao escopo `OWN` e nunca vai ao cliente. Vazio, só quem tem `ALL` recebe.
- O payload é só `type`, `id` e `version`: nada de dado pessoal, texto livre ou estado (RN-13). O cliente aplica a mudança ou rebusca o recurso.
- **Publique só quando algo mudou** e só o que o cliente precisa rebuscar. A ação recusada não publica. Exemplos do `housekeeping`: a publicação do plano do dia publica o plano, não uma mensagem por tarefa; a sugestão e o ajuste do plano não publicam; o conflito offline publica só na primeira marca (os seguintes não mudam a linha). Uma mudança que já chega por outro tópico não se repete (a UH pronta chega por `rooms.room-status`).
- Listener e job publicam pelo mesmo caminho, de dentro do caso de uso `@Audited` com transação de escrita.

## Inscrição e protocolo

- `GET /api/v1/stream?topics=a,b` com o mesmo `Authorization: Bearer` da API e, na reconexão, `Last-Event-ID`. Recusas: sem tópico, `400 VALIDATION_FAILED`; tópico não registrado, `400 UNKNOWN_STREAM_TOPIC` (campo `topics`); sessão revogada com o access token ainda válido, `401 UNAUTHENTICATED`; sem a permissão de algum tópico, `403 PERMISSION_DENIED` (a inscrição inteira é recusada).
- **Permissão e escopo são avaliados na inscrição e guardados na conexão:** uma permissão retirada só vale na reconexão (na API REST, vale na requisição seguinte). A conexão dura no máximo até o `exp` do token (15 min).
- A transação da inscrição (`readOnly`, `StreamService`) termina antes do stream: a conexão aberta não segura conexão de banco nem transação.
- Cada mensagem é um evento SSE com `event: <tópico>`, `id: <época>-<sequência>` (sequência global crescente; a época é sorteada a cada boot) e `data: {"type":…,"id":…,"version":…}`.
- A conexão começa por `event: ready` (sem `Last-Event-ID`, ou depois de repor em ordem as mensagens perdidas dos tópicos inscritos que o escopo alcança) ou por `event: reset` (o `Last-Event-ID` é de outro boot, ilegível, à frente da posição corrente ou anterior a uma mensagem que já saiu do buffer de algum tópico inscrito). Os dois levam `data: {}` e a posição corrente no `id`.
- **Ordem no cliente:** abrir o stream, esperar o `ready` e só então carregar o estado pela API. Ao contrário, uma mudança entre a carga e a inscrição se perde. No `reset`, descartar o estado local e recarregar.
- Comentários `: heartbeat` a cada 15 s mantêm a conexão viva nos proxies e fazem o servidor notar o cliente que sumiu (a falha aparece na escrita).

## Encerramento e limites

- No `exp` do access token: o cliente renova e reconecta com o `Last-Event-ID`.
- Na revogação da sessão ou desativação do usuário, depois do commit, pelo `DeviceSessionsRevoked` (`@EventListener` em processo, sem outbox, `src/main/kotlin/com/zeny/hotel/shared/application/realtime/RealtimeHub.kt:155`). Por isso toda revogação passa pela `SessionRevocations` do `iam` (`docs/modules/iam.md`).
- Mais de `max-connections-per-session` (3) conexões da mesma sessão: sai a mais antiga.
- Fila de envio de uma conexão acima de `buffer-size × tópicos + 64` quadros (`RealtimeHub.kt:328`), cliente que não acompanha: a conexão é encerrada e ele volta com o `Last-Event-ID`.
- Falha de escrita e parada do servidor: o hub é um `SmartLifecycle` que para antes do *graceful shutdown* do servidor web.
- Cada conexão tem a sua fila, esvaziada por uma *virtual thread* (`RealtimeHub.kt:314`): quem publica, no commit de uma requisição, nunca espera a rede de um cliente lento.

## Configuração e implantação

- `zeny.realtime.*` (`src/main/resources/application.yaml:227`): `buffer-size` (1000 mensagens por tópico), `heartbeat-interval` (`PT15S`) e `max-connections-per-session` (3).
- Instância única: com mais de uma, o caminho é `LISTEN/NOTIFY` (§10); até lá, não suba duas réplicas da `api`, porque cada uma teria o seu buffer e as suas conexões.
- Métrica `zeny_realtime_connections` (conexões abertas, `src/main/kotlin/com/zeny/hotel/shared/infrastructure/realtime/RealtimeMetrics.kt`).
- O Caddy repassa `/api/v1/stream` com `flush_interval -1` e sem tempo limite (`docker/caddy/routes.caddy:37`).
- A cadeia de segurança libera o despacho `ASYNC`, que é o fim da resposta assíncrona de uma requisição já autorizada.

## Segundo SSE: o do agente de impressão

`GET /api/v1/print-agents/me/jobs/stream` (realm `print-agent`) fica **fora** do `RealtimeHub`: o `Last-Event-ID` é a posição persistida do job, cada conexão consulta a fila no banco e o registro de conexões é próprio (`PrintAgentConnections`, também `SmartLifecycle`). Protocolo em `docs/ARCHITECTURE.md` §10 e §14. Um principal de serviço não se inscreve no `/api/v1/stream`.

## Testes

- `RealtimeStreamTest` (`src/test/kotlin/com/zeny/hotel/realtime/`) sobe um contexto próprio com `webEnvironment = RANDOM_PORT`, porque o `@IntegrationTest` é servlet simulado e não entrega SSE, e usa um cliente SSE de verdade (`src/test/kotlin/com/zeny/hotel/testsupport/SseTestClient.kt`; `openPath` abre outro caminho com outro cabeçalho de autorização). Buffer de 8, *heartbeat* de 1 s e 2 conexões por sessão, para provocar `reset`, despejo e limite rápido.
- O tópico só de teste `example-notes` (`src/test/kotlin/realtimeexample/`) tem permissão com `OWN`.
- Testes com janelas de tempo (como `HousekeepingTaskRealtimeTest`) são os primeiros suspeitos numa intermitência.
- `SessionRevocationEventsTest` confere o `DeviceSessionsRevoked` em cada revogação do `iam`.
