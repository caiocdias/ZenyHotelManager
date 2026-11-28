# ARCHITECTURE — Zeny Hotel Manager (servidor)

> Arquitetura do servidor · versão 0.1 (rascunho para revisão) · 2026-10-09
>
> O **o quê** está em [SPEC.md](SPEC.md). Este documento trata do **como**.

---

## 1. Visão geral

Este repositório contém **somente o servidor**: uma aplicação Kotlin/Spring Boot empacotada como imagem Docker. Ela expõe:

- uma **API REST** versionada, cujo contrato OpenAPI é publicado como artefato;
- um canal de **tempo real** (Server-Sent Events);
- um protocolo de **sincronização offline** para o app operacional.

Os clientes ficam em repositórios próprios e geram seus SDKs a partir do contrato OpenAPI:

- desktop: recepção, gerência e eventos;
- mobile: governança e manutenção;
- PDV: restaurante e bar;
- tela de produção: cozinha e bar;
- agente de impressão.

```mermaid
flowchart LR
  subgraph Clientes
    D["Desktop<br/>recepção · gerência · eventos"]
    M["App mobile<br/>governança · manutenção<br/>(offline)"]
    P["PDV<br/>restaurante · bar"]
    K["Tela de produção<br/>cozinha · bar"]
  end

  subgraph LAN["Rede do hotel"]
    PA["Agente de impressão"]
    PR[("Impressoras<br/>térmicas · A4")]
    T["Pinpad TEF /<br/>Smart POS"]
  end

  API["Servidor Zeny<br/>Kotlin · Spring Boot<br/>(Docker)"]
  DB[("PostgreSQL")]
  S3[("Arquivos<br/>S3 / MinIO")]

  subgraph Externos["Serviços externos"]
    CM["Channel manager"]
    FN["FNRH<br/>MTur / Serpro"]
    FI["Middleware fiscal"]
    PSP["PSP Pix"]
    ACQ["Adquirente"]
    FCM["Push (FCM)"]
  end

  D -->|REST + SSE| API
  M -->|REST + sync| API
  P -->|REST + SSE| API
  K -->|SSE| API
  PA -->|SSE / long-poll| API
  PA --> PR
  D --- T
  P --- T
  T <--> ACQ
  API --> DB
  API --> S3
  API <--> CM
  API --> FN
  API <--> FI
  API <--> PSP
  API --> FCM
```

---

## 2. Decisões arquiteturais

| # | Tema | Decisão | Motivo | Alternativas descartadas |
|---|---|---|---|---|
| D1 | Estilo | **Monólito modular** com Spring Modulith. Há um único deployável e cada módulo corresponde a um contexto do SPEC. Os limites entre módulos são verificados em teste. | Um único hotel e equipe pequena: um processo, um banco e transações locais. Os limites explícitos permitem extrair um serviço no futuro, se fizer sentido. | Microsserviços (custo operacional desproporcional); monólito sem limites (vira acoplamento) |
| D2 | Linguagem | **Kotlin 2.x** sobre **JDK 25 LTS** | Null-safety, `data`/`sealed`/`value` classes para um domínio rico, decidido na entrevista | Java 21+ |
| D3 | Framework | **Spring Boot 4.x**, Spring Security, Spring Data JPA e Spring Modulith 2.x | Ecossistema maduro para domínio transacional; o Modulith dá eventos com outbox e verificação de módulos | Ktor, Quarkus |
| D4 | Banco | **PostgreSQL 18**, com **um schema por módulo** | Transações ACID, `EXCLUDE` com `daterange` para evitar UH em dobro, JSONB para payloads e logs | MySQL |
| D5 | Persistência | **JPA/Hibernate** para agregados e **SQL via `JdbcClient`** para consultas e relatórios. Migrações com **Flyway**. | O JPA cobre bem o lado de escrita. Leituras complexas ficam em SQL explícito. | jOOQ (opção futura se o JPA incomodar), Exposed |
| D6 | API | REST/JSON em `/api/v1`, **code-first** com springdoc. O `api/openapi.yaml` é gerado no build e **versionado no repositório**. A CI barra mudanças incompatíveis. | Um único desenvolvedor do servidor. O contrato publicado continua sendo a fonte da verdade para os clientes. | Contract-first com geração de stubs (atrito em Kotlin); GraphQL |
| D7 | Autenticação | Usuários locais. **JWT de acesso curto (15 min)** e **refresh token opaco e rotativo por dispositivo**, com revogação. | Atende celulares pessoais e desligamentos imediatos sem depender de um IdP externo | Keycloak/IdP externo (opção futura via OIDC) |
| D8 | Autorização | Catálogo de permissões **em código**, roles no banco, **escopo** aplicado nas consultas, **limites** checados no domínio e **step-up** por PIN | Requisito da entrevista (SPEC §5.1) | RBAC fixo por enum de roles |
| D9 | Comunicação entre módulos | Chamadas síncronas à **API pública** do módulo para consultas e comandos. **Eventos de domínio** com o *Event Publication Registry* (outbox transacional) para efeitos colaterais. | Consistência forte onde é preciso (check-in) e desacoplamento com garantia de entrega no resto | Broker externo (Kafka/RabbitMQ), desnecessário em processo único |
| D10 | Tempo real | **SSE** por tópico, com reconexão via `Last-Event-ID` | Comunicação só servidor→cliente; mais simples que WebSocket e passa por proxies | WebSocket/STOMP |
| D11 | Offline | **Comandos idempotentes** (UUIDv7 gerado no cliente) e **pull incremental por cursor**. O servidor tem a palavra final. | Requisito do app operacional. Tarefas e checklists são majoritariamente *append-only*, então há poucos conflitos. | CRDT/replicação de banco |
| D12 | Integrações | **Portas e adaptadores** por provedor, com outbox, retry, backoff e idempotência. Modos **push e pull**. | Fornecedores ainda não definidos e servidor que pode ser local, sem portas abertas | Integração direta no código de domínio |
| D13 | Impressão | **Agente de impressão** na LAN que abre a conexão até o servidor (só saída) e recebe jobs | Funciona com o servidor na nuvem ou no local | Servidor imprimindo direto (só funciona on-prem) |
| D14 | Arquivos | Armazenamento **compatível com S3** (MinIO no compose; S3/R2 na nuvem), atrás de uma interface | Uma API para os dois ambientes, com URLs assinadas | Disco local, que complica backup e escala |
| D15 | Identificadores | **UUIDv7** gerados na aplicação, com números legíveis por sequência (`R-2026-000123`) | Permite gerar IDs offline no cliente, é ordenável e se indexa bem | Autoincremento |
| D16 | Tempo e dinheiro | `timestamptz` em UTC, `date` para datas de negócio, fuso do hotel na configuração. `Money` sobre `BigDecimal`/`numeric(14,2)`. | RN-01 e RN-02 | `double`, horário local no banco |
| D17 | Idioma do código | Código, API e banco em **inglês**; termos de domínio mapeados no glossário do SPEC | Convenção do ecossistema; evita acentos em identificadores | Português no código |
| D18 | Venda do PDV | A comanda paga no ponto de venda abre uma **conta `WALK_IN`** no `billing`, com lançamentos e pagamentos existentes (usuário, 2026-11-06) | O dinheiro entra no turno de caixa, na taxa de serviço e em `billing.report_postings` sem caminho novo; o A&B do snapshot tem uma só fonte | Livro financeiro próprio no `pos` (duplica taxa e conferência de caixa e cria duas fontes de receita) |
| D19 | Alertas | **Prometheus e Alertmanager** no compose, sem porta pública, com destino de entrega configurável (usuário, 2026-11-06) | As regras já existem, e o caminho é o mesmo em nuvem ou no hotel; o monitor externo do host fica no checklist de inauguração | Monitor externo gerenciado (fornecedor novo e, no hotel, endpoint exposto); decidir só com a Q-06 (alertas sem destinatário até lá) |
| D20 | Hospedagem | **VPS na nuvem**, com **HTTPS pelo Caddy e Let's Encrypt**; o ambiente é o `docker/compose.yaml` mais o override `docker/compose.prod.yaml`, só 80 e 443 publicadas e os segredos só no `docker/.env` do host (usuário, 2026-11-27, Q-06; "D2" do roadmap do M8) | Webhooks das integrações são possíveis, o destino do backup é o S3 da nuvem e o acesso externo dispensa túnel; o código é o mesmo do servidor no hotel | Servidor no hotel (hardware, nobreak e acesso remoto por conta do hotel) e túnel (Cloudflare Tunnel; dependência de um fornecedor no caminho de toda requisição) |

---

## 3. Módulos

### 3.1 Mapa de módulos

| Módulo (pacote) | SPEC | Responsabilidade | Depende de |
|---|---|---|---|
| `shared` | — | Kernel compartilhado: `Money`, `Percent`, IDs, `Address`, CPF/CNPJ, erros, contexto de segurança, infraestrutura de sync, idempotência e SSE | — |
| `iam` | ACS | Usuários, roles, catálogo de permissões, sessões e aprovações | shared |
| `audit` | ACS | Trilha de auditoria *append-only* | shared |
| `hotel` | CFG | Configuração, políticas, taxas e **data operacional** | shared, files |
| `staff` | PES | Colaboradores, setores, turnos e escala | shared, iam, hotel |
| `files` | — | Anexos (S3), URLs assinadas e cifragem de sensíveis | shared |
| `notifications` | NOT | Notificações internas, preferências e push | shared, iam |
| `printing` | NOT | Agentes, impressoras, fila de impressão e renderização de documentos (PDF e ESC/POS) a partir de templates dos módulos donos | shared, hotel, files |
| `checklists` | CHK | Modelos, versões, execuções e rotinas | shared, hotel, staff, files |
| `rooms` | UH | Tipos de UH, UHs, áreas, status e OOO/OOS | shared, hotel |
| `guests` | HOS | Hóspedes, empresas, consentimentos e LGPD | shared, files |
| `payments` | PAG | `PaymentIntent`, Pix, cartão, tokens e conciliação | shared, notifications |
| `fiscal` | FIS | Perfis fiscais, documentos e provedor fiscal | shared, hotel, files, notifications |
| `billing` | CTA | Contas, lançamentos, roteamento, caixa, caução e contas a receber | shared, hotel, guests, notifications, payments, fiscal, printing |
| `rates` | TAR | Planos, preços, restrições, pacotes e políticas | shared, hotel, rooms, billing |
| `reservations` | RES | Bookings, reservas, bloqueios, alocação e **disponibilidade** | shared, hotel, rooms, rates, guests, billing, notifications, printing |
| `frontdesk` | REC | Orquestra check-in/out, walk-in, troca de UH, recados e itens de empréstimo | shared, hotel, files, rates (só os tipos públicos da `ReservationsApi`: `RatePlanId`, `GuaranteeType`, `PackageId` e `PackageCharge`; nenhuma chamada à `RatesApi`), reservations, rooms, guests, billing, staff (só a `StaffApi`: o setor e o responsável dos recados), payments, fiscal, printing |
| `fnrh` | FNRH | Integração com a FNRH | shared, hotel, reservations, guests, notifications, `frontdesk` (só a porta `RegistrationCardLabels`, M6 E15) |
| `distribution` | DIS | Integração com o channel manager | shared, rooms, rates, reservations, notifications |
| `housekeeping` | GOV | Tarefas, distribuição, inspeção, achados e danos | shared, hotel, rooms, reservations, staff, checklists, billing, notifications |
| `inventory` | EST | Itens, locais, movimentos, fornecedores, compras e inventário | shared, checklists, files, notifications |
| `maintenance` | MAN | OS, ativos e preventivas | shared, hotel, rooms, staff, checklists, inventory, files, notifications |
| `linen` | ROU | Enxoval, lavanderia terceirizada e lavanderia do hóspede | shared, rooms, checklists, inventory, reservations, billing |
| `pos` | PDV | Pontos de venda, cardápio, comandas, produção e fichas técnicas | shared, hotel, staff, billing, payments, fiscal, inventory, reservations, printing |
| `events` | EVT | Espaços, eventos, propostas, contratos e BEO | shared, guests, reservations, billing, payments, pos, checklists, files, printing |
| `endofday` | FEC | Fechamento do dia: etapas, pendências e retomada | shared, hotel, rooms, reservations, billing, payments, reporting (só a `ReportingApi`: snapshot, arquivo e pendências do fechamento), notifications |
| `reporting` | REL | Estatísticas diárias, KPIs, relatórios e arquivo de PDFs do fechamento | shared, hotel, files, printing (estes dois desde a E23), mais as *views* de leitura publicadas pelos módulos (§11) |

O grafo de dependências é **acíclico**, e o teste `ApplicationModules.verify()` falha se surgir um ciclo.

**Regra por camadas.** A tabela acima registra as dependências conhecidas, mas a regra que vale é a das camadas de §3.2: um módulo pode depender de qualquer módulo de uma **camada inferior** e de qualquer módulo da camada **Plataforma**, desde que o grafo continue acíclico. Numa camada com **ordem interna** registrada em §3.2 (hoje só a Hospedagem: `rates` < `reservations` < `frontdesk`), um módulo também pode depender dos que vêm antes dele na ordem, nunca dos que vêm depois. Uma dependência nova que siga essa regra não precisa de aprovação: basta acrescentá-la à tabela na mesma mudança. Depender de outro módulo da mesma camada fora dessa ordem (fora da Plataforma) ou de uma camada superior exige inversão; as arestas de mesma camada já na tabela que não seguem uma ordem interna (como `billing` → `payments` e `endofday` → `reporting`) são exceções registradas, e uma nova exige decisão. As arestas `reservations` → `rates`, `frontdesk` → `reservations` e `frontdesk` → `rates` seguem a ordem da Hospedagem e deixaram de ser exceções (decisão do usuário, 2026-11-12); o alcance de `frontdesk` → `rates` continua o da tabela, só os tipos públicos que a `ReservationsApi` usa, porque preço e política chegam congelados na reserva, e ampliá-lo exige decisão.

Consequências práticas:

- `files`, `notifications`, `printing` e `hotel` são serviços de plataforma: qualquer módulo de negócio pode chamá-los. Quem gera um aviso (estoque mínimo, falha de integração, pendência do fechamento) chama `notifications`; quem é dono de um documento (ficha, extrato, confirmação, proposta) monta os dados e chama `printing` para renderizar e enfileirar.
- `notifications` e `printing` nunca escutam eventos de módulos de negócio, porque isso criaria dependência para cima.

Quando um módulo de baixo nível precisa reagir a algo de um módulo acima, a dependência é invertida:

- **por evento**: o de cima publica, o de baixo não sabe quem escuta;
- **por porta**: o de baixo define uma interface que o de cima implementa.

Exemplos:

- O fechamento do dia avança a data por meio de `hotel`. A governança escuta `BusinessDateAdvanced`, publicado por `hotel`, em vez de depender de `endofday`.
- `checklists` não conhece estoque, rouparia nem manutenção. Esses módulos escutam `ChecklistCompleted` e tratam as ações que lhes dizem respeito.
- `billing` não conhece reservas. Uma conta referencia seu dono por `FolioOwner(type, id)`, e o extrato descreve o dono (nome, UH, datas) pela porta `FolioOwnerDescriber`, que o `billing` define e quem é dono do tipo implementa (o `reservations` para `RESERVATION`). Do mesmo modo, a ficha de registro do `frontdesk` lê os rótulos dos códigos da FNRH pela porta `RegistrationCardLabels`, que o `frontdesk` define e o `fnrh` implementa (a única aresta `fnrh` → `frontdesk`).
- `guests` não reescreve referências em outros schemas ao mesclar perfis duplicados: publica `GuestsMerged`, e cada módulo que guarda o id de um hóspede (o primeiro é `reservations`) escuta o evento e reponta as próprias referências do absorvido para o sobrevivente.
- Ao fechar uma comanda, o próprio `pos` chama `fiscal` (NFC-e) e `inventory` (baixa por ficha técnica). `fiscal` e `inventory` estão em camadas inferiores e não escutam `TabClosed`.

### 3.2 Camadas de módulos

Cada seta resume as dependências entre os grupos; dentro da Hospedagem, as setas mostram a ordem interna da camada.

**Ordem interna da Hospedagem** (decisão do usuário, 2026-11-12): `rates` < `reservations` < `frontdesk`. Um módulo da camada pode depender de quem vem antes dele nessa ordem, nunca de quem vem depois: `reservations` usa `rates` (vendabilidade, preço, cotação e calendário), e `frontdesk` usa `reservations` (a reserva e as transições de hospedagem) e os tipos públicos de `rates` que a `ReservationsApi` expõe. `rates` não depende de `reservations` nem de `frontdesk`, e `reservations` não depende de `frontdesk`; o que precisar ir no sentido contrário usa evento ou porta (§3.1). A ordem só registra as arestas que o código já tem, e o `ModularityTest` continua conferindo as dependências exatas de cada módulo. Alternativa descartada: manter as três arestas como exceções por aresta, cada uma exigindo decisão própria, o que não dizia qual sentido era proibido.

```mermaid
flowchart TB
  subgraph PLAT["Plataforma"]
    plat_m["shared · iam · audit · hotel · staff<br/>files · notifications · printing · checklists"]
  end
  subgraph CAD["Cadastros"]
    cad_m["rooms · guests"]
  end
  subgraph FIN["Financeiro"]
    fin_m["payments · fiscal · billing"]
  end
  subgraph HOSP["Hospedagem"]
    hosp_fd["frontdesk"] --> hosp_res["reservations"] --> hosp_rat["rates"]
    hosp_fd --> hosp_rat
  end
  subgraph OPS["Operações"]
    ops_m["housekeeping · maintenance<br/>inventory · linen"]
  end
  subgraph COM["Comercial"]
    com_m["pos · events · distribution"]
  end
  subgraph GOVI["Integração governamental"]
    gov_m["fnrh"]
  end
  subgraph FEC["Fechamento e relatórios"]
    fec_m["endofday · reporting"]
  end

  CAD --> PLAT
  FIN --> CAD
  HOSP --> FIN
  OPS --> HOSP
  COM --> OPS
  COM --> HOSP
  GOVI --> HOSP
  FEC --> HOSP
```

---

## 4. Estrutura do código

Há um único projeto Gradle (Kotlin DSL, com *version catalog*). Cada pacote de primeiro nível abaixo da raiz é um módulo do Modulith. O que fica **na raiz do pacote do módulo** é a API pública: interfaces de serviço, DTOs e eventos. Os subpacotes são internos.

```
.
├── api/
│   └── openapi.yaml                 # contrato publicado (gerado no build, versionado)
├── docker/
│   ├── Dockerfile
│   └── compose.yaml                 # api, db, storage, proxy, backup
├── gradle/libs.versions.toml
├── build.gradle.kts
└── src/
    ├── main/
    │   ├── kotlin/com/zeny/hotel/            # pacote base (confirmado em 2026-10-13)
    │   │   ├── ZenyHotelApplication.kt
    │   │   ├── shared/                        # kernel: money, ids, time, errors, sync, sse, security
    │   │   ├── iam/
    │   │   ├── reservations/
    │   │   │   ├── ReservationsApi.kt         # API pública (interface + DTOs)
    │   │   │   ├── ReservationEvents.kt       # eventos publicados
    │   │   │   ├── domain/                    # agregados, value objects, regras (sem Spring)
    │   │   │   ├── application/               # casos de uso, transações, autorização
    │   │   │   ├── infrastructure/            # JPA, adapters, jobs
    │   │   │   └── web/                       # controllers REST, DTOs de API
    │   │   └── …                              # demais módulos, mesma estrutura
    │   └── resources/
    │       ├── application.yaml
    │       └── db/migration/<módulo>/V2026_10_09_1200__create_reservations.sql
    └── test/
        └── kotlin/com/zeny/hotel/
            ├── ModularityTest.kt              # ApplicationModules.verify() + documentação gerada
            └── …                              # testes por módulo
```

Regras internas de cada módulo, verificadas com ArchUnit:

- `domain` não depende de Spring, JPA nem de `web`/`infrastructure`. As anotações JPA ficam toleradas nas entidades por pragmatismo.
- `web` só fala com `application`.
- Outros módulos só usam o que está na raiz do pacote.

---

## 5. Fluxo de uma requisição

1. **`web`**: o controller valida o formato do DTO, converte para comando e chama o caso de uso.
2. **`application`**: o caso de uso abre a transação, aplica **autorização** (permissão, escopo e aprovação), carrega o agregado, executa e persiste.
3. **`domain`**: o agregado aplica as regras de negócio, incluindo limites (ex.: desconto ≤ limite) e transições de estado, e registra **eventos de domínio**.
4. **Commit**: na mesma transação, os eventos são gravados no *Event Publication Registry*, a tabela de outbox do Modulith.
5. **Pós-commit**: os listeners (`@ApplicationModuleListener`) rodam de forma assíncrona e em transação própria. O que falhar fica pendente e é reprocessado com backoff exponencial (1 min dobrando até 1 h); a que ainda falha 24 h depois da publicação é abandonada (fica na tabela, sai do reenvio automático, gera alerta e é reenviada à mão). As concluídas são apagadas depois de 7 dias.
6. A **auditoria** é gravada na mesma transação do caso de uso, via aspecto `@Audited(action)` que captura antes e depois: o caso de uso descreve as entidades que muda pela porta `AuditContext` (o retrato de antes é lido ao acompanhar a entidade e o de depois no fim do método), e o aspecto, que roda dentro da transação, entrega as entradas à porta `AuditTrail` do `shared`, implementada por `audit`. Rollback não deixa entrada, e uma falha ao gravar a entrada desfaz a escrita. Todo caso de uso de escrita leva a anotação (regra ArchUnit).
   - **Rollback em toda exceção** (decisão do usuário, 2026-11-13, H12 do M6; implementada pela M6 E18): o `@EnableTransactionManagement` do `shared` usa `rollbackOn = RollbackOn.ALL_EXCEPTIONS`. Assim, qualquer exceção que escape de um caso de uso, inclusive uma *checked*, que o Kotlin não declara, desfaz a escrita, e a escrita nunca fica confirmada sem trilha. A única exceção é o `noRollbackFor` explícito de quem precisa gravar a recusa (`recordRejections`, como a falha de login). Alternativa descartada: `rollbackFor = Throwable` em cada caso de uso, que depende de lembrar a anotação.
   - **Transação unida (efeito novo do rollback em toda exceção):** um método `@Transactional` chamado de dentro de outra transação (propagação `REQUIRED`) que deixa escapar uma *checked* marca a transação externa só para rollback. Se o chamador engolir a exceção e seguir, o commit dele falha com `UnexpectedRollbackException`, e nada do que ele gravou fica (antes, a *checked* confirmava a transação inteira). Quem precisa sobreviver à falha de um passo declara `noRollbackFor` no passo ou o roda em transação própria (`REQUIRES_NEW` ou `TransactionTemplate`). Provado em `RollbackOnAllExceptionsTest`, e avisado no KDoc de `TransactionOrderingConfiguration`.
7. O broadcaster **SSE** recebe os eventos relevantes depois do commit e notifica os clientes inscritos.

Concorrência: os agregados têm `version` para lock otimista, que a API expõe como `ETag`/`If-Match`. Pontos de disputa usam lock pessimista curto, como os contadores de disponibilidade por tipo/data (§11).

---

## 6. Comunicação entre módulos — exemplos

### 6.1 Check-in (orquestração síncrona e efeitos assíncronos)

```mermaid
sequenceDiagram
  autonumber
  participant C as Desktop (recepção)
  participant FD as frontdesk
  participant G as guests
  participant RM as rooms
  participant B as billing
  participant R as reservations
  participant OB as Outbox (eventos)
  participant F as fnrh

  C->>FD: POST /api/v1/reservations/{id}/check-in
  FD->>B: conta da reserva aberta?
  FD->>G: identificação sem número (documentos, menores) e alertas de restrição
  FD->>RM: isReadyForCheckIn(room)? (sem trava: o erro sai cedo)
  FD->>R: checkIn() — trava a reserva, confere a RN-24
  FD->>B: registrar caução — trava a conta
  FD->>RM: markOccupiedIfReady(room) — trava a UH e confere a RN-05 de novo
  Note over FD,OB: mesma transação — tudo ou nada
  R-->>OB: GuestCheckedIn
  FD-->>C: 200 OK
  OB-)F: enviar check-in à FNRH (retry automático)
```

A governança não escuta `GuestCheckedIn` nem os eventos de reserva (decisão do usuário, 2026-11-18, H19 do roadmap do M6; SPEC §8.3). O plano do dia sai do `BusinessDateAdvanced`, e a distribuição sugerida relê as chegadas da data e a hora prevista de chegada de cada uma (M6 E22) no momento da sugestão. Dos eventos de hospedagem, o `housekeeping` só escuta `GuestCheckedOut` e `RoomMoved`, que geram a tarefa de saída na UH que ficou vaga.

Ordem real (M5 E02): as conferências sem escrita vêm antes (conta aberta, hóspedes pela `GuestsApi.identification`, que não decifra nada, anexo da comprovação do menor, UH alocada e pronta) e as escritas depois, sempre com as travas na ordem **reserva → conta → UH**. A transição da reserva vem **antes** da caução porque o cancelamento trava a reserva e depois a conta (para lançar a multa): com a caução primeiro, um check-in e um cancelamento simultâneos da mesma reserva travariam em ordem oposta (deadlock). A UH é ocupada por último, e a RN-05 é conferida de novo **com a linha da UH travada** (`RoomsApi.markOccupiedIfReady`): dois check-ins simultâneos na mesma UH (um day use e um pernoite alocados nela, que não conflitam nos meios-dias) se enfileiram na trava, e o segundo encontra a UH ocupada e é recusado (`409 ROOM_NOT_READY`), com a própria transação inteira desfeita.

### 6.2 Checklist concluído offline

```mermaid
sequenceDiagram
  autonumber
  participant M as App da camareira
  participant S as sync (shared)
  participant HK as housekeeping
  participant CK as checklists
  participant RM as rooms
  participant OB as Outbox (eventos)
  participant INV as inventory
  participant LN as linen
  participant MT as maintenance

  M->>S: POST /api/v1/sync/commands [housekeeping.complete-task{commandId, taskId, answers,…}]
  S->>S: commandId já processado? → devolve resultado anterior
  S->>HK: handler registrado para o comando (posse decidida com a tarefa travada)
  HK->>CK: completeExecutionIfOpen(execution, answers, occurredAt) — o checklist conclui por dentro do comando
  HK->>RM: markCleanIfDirty(room, requiresInspection)
  CK-->>OB: ChecklistCompleted (com ações)
  HK-->>OB: HousekeepingTaskCompleted
  S-->>M: resultados por comando
  OB-)INV: ConsumeStock → saída do carrinho
  OB-)LN: LinenExchange → em uso ↔ suja
  OB-)MT: OpenOccurrence(MAINTENANCE) → nova OS
  OB-)HK: OpenOccurrence(LOST_AND_FOUND, DAMAGE) → achado, dano (M6 E06)
```

A conclusão offline é o comando `housekeeping.complete-task` (M6 E19), irmão de `housekeeping.start-task`, `pause-task`, `resume-task`, `refuse-task` e `retry-task`: o checklist da tarefa é concluído pela própria conclusão da tarefa, na mesma transação, e não por um comando `checklists.*` à parte. O aparelho conhece as tarefas pela fonte `housekeeping-tasks` (§9).

A inspeção offline (M6 E05, D7) segue o mesmo caminho, pelo mesmo caso de uso da inspeção online: `housekeeping.start-inspection` (`taskId` e, opcional, o `checklistVersionId` de inspeção que o aparelho tem, com os alertas da E19; o `commandId` vira o id da inspeção), `housekeeping.complete-inspection` (`taskId`, `result`, `answers` com o `answeredAt` corrigido e `rejectedItems`; sem início, numa tarefa sem modelo de inspeção, abre e conclui com o `commandId` como id) e `housekeeping.inspect-room` (a inspeção voluntária, `roomId`). A conclusão leva a tarefa `AWAITING_INSPECTION → DONE` (UH Limpa com inspeção pendente a Inspecionada, `markInspectedIfPending`) ou `AWAITING_INSPECTION → REJECTED` (UH a Suja, `rejectInspectionIfPending`), com o checklist de inspeção concluído por dentro dela e as fotos toleradas com alerta. Exigem `housekeeping.inspections.perform`; a tarefa já inspecionada online dá `REJECTED` com `HOUSEKEEPING_TASK_TRANSITION_NOT_ALLOWED`, sem segunda inspeção. O inspetor conhece as tarefas pela fonte `housekeeping-inspections` (§9).

Os achados e os danos (M6 E06) chegam ao `housekeeping` por dois caminhos offline:

- **Registro direto** pela camareira: os comandos `housekeeping.report-lost-found` (`roomId` ou `areaId`, `description`, `storagePlace` opcional) e `housekeeping.report-damage` (`roomId` ou `areaId`, `description`, `estimatedCost` opcional, em texto decimal como na API online, até 2 casas e 99999.99), com `housekeeping.occurrences.report` (D6). O `commandId` vira o id do registro, com origem `OFFLINE`, e o `occurredAt` corrigido é o instante do fato. No dano, esse instante decide o vínculo sugerido à reserva da UH. O resultado do comando não traz a reserva nem o hóspede (RN-13).
- **Ação do checklist:** o ouvinte `HousekeepingOccurrenceListener` (D5) recebe o `ChecklistCompleted` e trata as ações `OPEN_OCCURRENCE` de tipo `LOST_AND_FOUND` e `DAMAGE`. O sujeito da execução precisa ser:
  - uma tarefa da governança (`housekeeping.task`);
  - uma inspeção (`housekeeping.inspection`), só pela execução do checklist dela (o `executionId` do evento é o `checklistExecutionId` da inspeção);
  - a UH (`rooms.room`) ou a área (`rooms.area`) de uma rotina (`routineId` presente).

  O sujeito de uma execução avulsa é escolhido pelo cliente: a UH ou a área fora de rotina e a inspeção citada por outra execução são ignoradas. O ouvinte registra:
  - a origem `CHECKLIST`, com o executor como quem registrou;
  - o `completedAt` como instante do fato;
  - a descrição com o rótulo do item, a `category` e a `note` da ação, até 500 caracteres.

  Ele é idempotente por execução, item e tipo (índice único da origem em cada tabela), e a reentrega não duplica. Uma execução à parte de uma rotina (`duplicateOf`) cria o próprio registro. O dano que vem de uma tarefa `CHECKOUT` ou `ROOM_MOVE` nunca vincula reserva. Outros sujeitos são ignorados com log (só ids e tipo), e também a UH, a tarefa ou a inspeção inexistente e a rotina sem local.

A manutenção (M6 E08) também consome o `ChecklistCompleted`, sem depender do `housekeeping`: o **local da execução** vem no próprio evento (`ChecklistCompleted.location`, `ChecklistLocation(roomId | areaId)`). O `checklists` o grava ao iniciar a execução, informado pelo módulo dono do sujeito (a governança passa a UH ou a área da tarefa e da inspeção em `ChecklistsApi.startExecution(..., location)`), ou o deriva do sujeito `rooms.room`/`rooms.area` de uma rotina; a execução avulsa iniciada pelo cliente fica sem local. O ouvinte `MaintenanceChecklistListener` abre uma OS de origem `CHECKLIST` por ação `OPEN_OCCURRENCE` de tipo `MAINTENANCE` com local existente e ativo (conferido pela `RoomsApi`), com o executor como quem abriu e a descrição montada por `ChecklistTriggeredAction.describe` (a mesma regra dos achados e danos); é idempotente pela execução de referência (`duplicateOf ?: executionId`) e pelo item, com trava consultiva por chave contra entregas simultâneas. Decisão do orquestrador sob autorização do usuário (2026-11-19), revisável: alternativas descartadas no plano da E08 (D1).

### 6.3 Aprovação de superior (step-up)

```mermaid
sequenceDiagram
  autonumber
  participant C as Cliente (recepcionista logada)
  participant A as iam
  participant B as billing

  C->>B: POST /folios/{id}/postings/{pid}/reverse
  B-->>C: 403 APPROVAL_REQUIRED {action: "folio.reverse", resourceRef}
  C->>A: POST /auth/approvals {action, resourceRef, approverLogin, approverPin, reason}
  A->>A: aprovador tem a permissão? PIN válido?
  A-->>C: approvalToken (uso único, 2 min, vinculado a ação + recurso + solicitante)
  C->>B: repete a requisição com X-Approval-Token
  B->>A: consumir token (valida vínculo)
  B->>B: estorna e audita (solicitante + aprovador)
  B-->>C: 201 Created
```

---

## 7. API

| Tema | Convenção |
|---|---|
| Base e versão | `/api/v1`. Mudança incompatível vai para `/api/v2`. Endpoints descontinuados recebem os headers `Deprecation`/`Sunset`. |
| Recursos | Inglês, plural, kebab-case: `/reservations`, `/housekeeping-tasks`. Transições de estado como subrecurso de ação: `POST /reservations/{id}/check-in`. |
| Contrato | Gerado com springdoc no build em `api/openapi.yaml` e versionado. A CI regenera e falha se houver diff não commitado. O `oasdiff` bloqueia *breaking changes* em `v1`. A exceção é remover um endpoint que já estava marcado como `deprecated` no contrato anterior (e, se ele tiver `x-sunset`, só depois dessa data): primeiro se deprecia, depois se remove. Todo campo que o servidor exige no corpo sai `required` no schema de request, gerado a partir do DTO (decisão do usuário, 2026-11-18, H20 do roadmap do M6; **implementada pela M6 E20** por uma regra única no `shared`, `shared/web/RequiredRequestProperties.kt`, sem anotação por DTO). D1: a regra vale nos dois sentidos: `@NotNull`, `@NotBlank` ou `@NotEmpty` no campo ou no getter, ou propriedade Kotlin não anulável sem valor padrão, sai `required`; o resto (anulável sem essas anotações, ou com valor padrão, que o servidor aceita ausente) não sai. Para um campo novo ser opcional, basta ser anulável sem anotação ou ter valor padrão. O valor padrão sai do campo, que fica `required`, em dois casos: num DTO exclusivo de alteração ou substituição (usado só pelo `PUT`, `PATCH` ou "replace", como a edição em massa dos preços), quando o padrão, na ausência, sobrescreveria o valor gravado; e quando o domínio recusa o próprio padrão (como a lista vazia das reservas de um pedido). Um DTO compartilhado entre a criação e a alteração mantém o padrão, que é legítimo na criação; o risco de a ausência no `PUT` sobrescrever o gravado fica anotado para o `arquiteto` (separar o DTO de alteração). Decisão do orquestrador na rodada de correção final da M6 E20. D3: o `nullable` não muda (o campo anulável com `@NotNull` segue `nullable` e `required`). D5: um schema que alguma resposta também alcança não perde `required` (tirar seria `ERR` na resposta), só ganha os da regra. Marcar os schemas que já existiam seria `ERR` no `oasdiff` ("propriedade de request passou a ser obrigatória") e foi aceito **uma única vez**, na M6 E20, porque o servidor já recusava esses campos ausentes e nenhum cliente estava em produção (na E20 nenhum caso apareceu: a mudança só tirou `required` de campos com valor padrão); depois dela, a regra do `oasdiff` volta a valer sem exceção. |
| Erros | RFC 9457 (`application/problem+json`) com `code` estável (`ROOM_NOT_READY`, `APPROVAL_REQUIRED`, `LIMIT_EXCEEDED`), `detail` e `errors[]` por campo. Uma referência inexistente no corpo (um id de outro recurso que não existe) dá `400` com código `…_UNKNOWN_…` (`UNKNOWN_FOLIO`, `CLEANING_TYPE_UNKNOWN_ROOM_TYPE`), não `422`; a referência que existe mas viola uma regra (contexto incompatível, inativa) dá `422` (decisão do usuário, 2026-11-17, H16 do roadmap do M6). **Exceção** (confirmada pelo usuário em 2026-11-18, H19 do M6): quando a referência é validada contra um conjunto que depende da data, e não contra o cadastro, a ausência é violação de regra e dá `422`. Caso único hoje: na distribuição da governança, um colaborador que não existe ou não está escalado na data dá `422 ASSIGNMENT_EMPLOYEE_NOT_SCHEDULED` (M6 E03, D11). **Número de cartão no texto de um corpo** (M7 E21, RNF-10): a anotação `@NoCardNumber` (`shared`; detecção em `CardNumbers.looksLikeCardNumber`: sequência de 13 a 19 dígitos que passa no Luhn, contígua ou em grupos separados por um espaço ou um hífen, inclusive o PAN seguido de CVV ou validade; além do prefixo de grupos do candidato, a recusa testa janelas de grupos inteiros a partir de **qualquer** grupo, só nos agrupamentos canônicos de PAN 4-4-4-4, 4-4-4-4-1 a 3, 4-4-4-1 a 3, 4-6-5 e 4-6-4, para pegar `parcela 1 4111 1111 1111 1111` sem que uma lista como `UHs 101 102 103 104 105` seja recusada; custo linear) recusa o valor com `400` e `code = CARD_NUMBER_NOT_ACCEPTED` no problema e no campo, sem eco do valor. Custo aceito: uma lista de quatro ou mais grupos de 4 dígitos (anos, códigos como `1001 1002 1003 1004`) casa com o 4-4-4-4 e é recusada quando a janela passa no Luhn (cerca de 1 em 10); as UHs do hotel têm 3 dígitos. Entre as violações de validação (corpo e parâmetros, pelos dois caminhos do Spring, no `validationProblem` do `ApiExceptionHandler`), a da guarda **vence** as demais: o `code` do problema é `CARD_NUMBER_NOT_ACCEPTED` sempre que houver uma. O erro de leitura do corpo (Jackson) vem antes e segue `VALIDATION_FAILED`. A anotação vai em toda propriedade de texto (e coleção de texto) dos corpos de `billing.web`, de `payments.web` (credencial do provedor e corpo do webhook, fronteira de confiança) e do `CheckInPreAuthorizationRequest` do `frontdesk.web`; o `CardNumberGuardArchitectureTest` falha quando um DTO novo desses pacotes a esquece, quando a anotação está num tipo que o validador não aceita e quando um tipo de request do `frontdesk.web` fora da lista tem campo de cartão (`nsu`, `authorizationCode`, `cardBrand`, `cardLast4`); o `pos.web` do M8 entra na lista. O texto livre de `reservations`, `guests` e dos recados da recepção fica fora da recusa (a máscara do log vale para todos): estendê-la é decisão de escopo do usuário. Custos aceitos: cerca de 1 em 10 sequências contíguas de 13 a 19 dígitos que não são cartão (CNPJ sem máscara, telefone com DDI) é recusada num texto livre; um PAN em grupos com dígitos colados no primeiro ou no último grupo (`14111 1111 1111 1111`) escapa da recusa e da máscara; um `txid` alheio que passe no Luhn derruba o aviso do webhook, e o polling cobre (RNF-02). Os valores de NSU e autorização seguem as regras do M3 (até 20 letras e dígitos, no máximo 12 dígitos: `PAYMENT_INVALID` e `PRE_AUTHORIZATION_INVALID` valem quando o valor não passa no Luhn). *Alternativa descartada:* `VALIDATION_FAILED` no problema com o código só no campo (a convenção sem precedência), porque o M3 já dava um código específico no problema para o PAN e o contrato pede `code` estável |
| Idempotência | Header `Idempotency-Key` obrigatório em POSTs com efeito financeiro ou externo (pagamentos, lançamentos, emissão fiscal). A resposta fica guardada por 24h, qualquer que seja o status, salvo o `409 CONCURRENT_UPDATE` (D4 do plano da M6 E21, decisão do orquestrador sobre o achado I2 da revisão de arquitetura, a confirmar pelo usuário): nele o banco desfez a transação do caso de uso e a operação é retentável, então o `IdempotencyFilter` **libera a chave**, como já faz na recusa de segurança, e o reenvio com a mesma chave executa de novo. O sinal é explícito: o `ApiExceptionHandler` grava o atributo `IdempotencyFilter.RELEASE_KEY_ATTRIBUTE` da requisição só nesse caso, e o filtro o confere depois do `chain.doFilter`; nunca pelo status nem pelo corpo, e qualquer outro `409` (de domínio, como `ROOM_ALREADY_ASSIGNED`, ou o de trava de domínio) continua guardado. Alternativa descartada: guardar o `409` e documentar que o reenvio pede chave nova, o que contradiz "retentável". Risco que fica: num caso de uso com mais de uma transação, o reenvio refaz também o que a primeira já confirmou (o mesmo risco de reenviar com chave nova). |
| Concorrência | `ETag` com a versão do agregado; `If-Match` nas alterações; `412` em conflito. Um deadlock (`40P01`) ou uma espera de trava além do `lock_timeout` (`55P03`) que escapa de um caso de uso dá `409 CONCURRENT_UPDATE`, retentável, sem a mensagem do banco; o tratamento próprio de um módulo, como a retomada do `endofday`, vem antes. No protocolo offline, a mesma falha continua `COMMAND_FAILED` (reenviar). Decisão do `arquiteto`, 2026-11-18 (H21 do roadmap do M6), implementado pela M6 E21: o `ApiExceptionHandler` acha o SQLSTATE em qualquer `java.sql.SQLException` da cadeia de causas, inclusive no `getNextException` (erro de lote), com teto de elos e proteção contra ciclo, qualquer que seja a exceção que a embrulha (`CannotAcquireLockException`, `PessimisticLockingFailureException`, `UncategorizedSQLException`, `JpaSystemException`…); outro SQLSTATE e a `UnexpectedRollbackException` sem causa (transação unida que outro marcou para desfazer, §5) seguem `500`. O log (WARN) leva o método, o caminho, a classe da exceção e o SQLSTATE, nunca a mensagem do banco, e o contador `zeny.api.concurrent.updates` do Micrometer (etiqueta `sqlstate`, `40P01` ou `55P03`) conta as ocorrências, para um deadlock recorrente aparecer sem a mensagem (D3 do plano da E21, §16). A chave de idempotência é liberada (linha "Idempotência") |
| Paginação | Por cursor: `?cursor=…&limit=…`. O cursor é opaco e não assinado: as chaves são entrada não confiável. Cursor ilegível ou com chave de data ou de instante fora do alcance que o PostgreSQL e o driver guardam (`StorableRange` do `shared`, §11: de `-4712-01-01`, o piso efetivo do driver, a `+5874897-12-31` nas datas e a `+294276-12-31T23:59:59.999999Z` nos instantes, extremos inclusivos) dá `400 INVALID_CURSOR`, recusado pelo próprio `PageCursor` (`instant` e `localDate`) e não por consulta (decisão do usuário, 2026-11-13, H12 e H13 do M6; implementada pela M6 E18) |
| Enums de resposta que crescem | Decisão do usuário em 2026-10-19 (M3 E05): uma propriedade de resposta cujo conjunto de valores vai crescer (tipos de lançamento, origens, situações que ganham valores a cada marco) sai no contrato como `string` com a lista em `x-extensible-enum`, não como `enum`, porque acrescentar um valor a um `enum` de resposta é *breaking change* (o `oasdiff` o barra: um cliente gerado do contrato anterior falharia no valor novo). Declara-se marcando a propriedade do DTO com `@field:ExtensibleEnum` (`shared`); a lista é gerada das constantes do `enum` Kotlin. O cliente **precisa tolerar valores desconhecidos** (tratá-los como "outro", sem falhar). Um `enum` fechado e estável (dias da semana, `OPEN`/`CLOSED`) continua `enum`; trocar um `enum` já publicado para `x-extensible-enum` muda o tipo gerado nos clientes e precisa de decisão registrada. Primeiro uso: `type` do lançamento (`PostingResponse`). |
| Resposta que varia com a permissão | Decisão do usuário em 2026-11-15 (revisão humana da M6 E17, H14 do roadmap do M6). Quando o corpo de sucesso depende da permissão de quem chama, a resposta declara `oneOf` com o esquema completo e o reduzido, **sem discriminador**. Os ramos são disjuntos pelo `required`: o reduzido exige ao menos uma propriedade que o completo não tem, e o completo exige uma que o reduzido não tem. Nenhum ramo usa `additionalProperties: false`, para preservar a evolução aditiva. O media type de sucesso não muda (trocá-lo é `ERR` no `oasdiff`). Qual corpo devolver é decidido no caso de uso (camada `application`, §8.2): depois do `require` da escrita, na mesma transação, ele pergunta `Authorization.grantOrNull` e, sem a permissão, não monta o objeto completo; o controller só traduz. Consequências: o `oasdiff` acusa `warning` `response-body-wrapped-in-one-of-original-preserved`, não `ERR`, e com o ogen 0.16.1 os clientes gerados recebem essas operações como `JsonElement`, e cabe ao cliente distinguir os ramos pelo `required`. Alternativa descartada: o discriminador, que pede uma propriedade nova no esquema completo de todas as operações que o usam. Primeiro uso: as escritas `restrictGuest`, `liftGuestRestriction` e `mergeGuests` do `guests` (M6 E17), com `oneOf: [GuestResponse, GuestWriteSummaryResponse]`; o reduzido é `{id, restricted}`, e o completo exige `fullName`. |
| Datas e valores | ISO-8601. Instantes em UTC (`Z`), datas de negócio como `YYYY-MM-DD`. Dinheiro como string decimal (`"123.45"`), sempre em BRL. A leitura é estrita (decisão do usuário, 2026-11-13, H13 do M6; implementada pela M6 E18): numa data (`format: date`) só vale o texto `YYYY-MM-DD`, e num instante (`format: date-time`) só o texto ISO-8601. Número (epoch) ou data-hora numa data, e número num instante, dão `400 VALIDATION_FAILED` com o erro no campo. Só vale texto, sem espaço nas pontas: epoch em texto, array e objeto também são recusados, e o ano com sinal e mais de 4 dígitos (`-4712-01-01`, `+5874897-12-31`) é lido. O texto vazio (`""`) numa data ou num instante, obrigatório ou opcional, dá `400 VALIDATION_FAILED` com `INVALID_FORMAT` no campo; "sem valor" é o campo ausente ou `null`, que seguem como antes. A regra vale para os corpos JSON da API e para os payloads dos comandos offline (§9), pelo mesmo mapeador: o comando fora do formato volta `REJECTED` com o código `COMMAND_PAYLOAD_INVALID`, sem efeito e sem ficar guardado. **Extensão decidida em 2026-11-18** (H20 e H21 do roadmap do M6, implementada pela M6 E20): a mesma leitura vale para datas e instantes em query string e caminho (só ISO-8601 dentro do `StorableRange`: o formato curto do locale, a época em milissegundos, a data-hora numa data e o valor fora da faixa dão `400 VALIDATION_FAILED` com o parâmetro em `errors[]` e `INVALID_FORMAT`; **implementada pela M6 E20**, por conversores de `String` para `LocalDate` e `Instant` registrados no MVC (`shared/web/StrictParameterFormats.kt`), sem código por endpoint e sem `@DateTimeFormat`; D2: `?param=` vazio num parâmetro opcional segue "ausente", como o Spring sempre tratou, e num obrigatório dá `400` no parâmetro); no corpo, **implementada pela M6 E20**: data ou instante fora do `StorableRange` (§11) é recusado (`+5874898-01-01`, `-4713-12-31`, `+294277-01-01T00:00:00Z`; os extremos do intervalo passam, exceto o `occurredAt` e o `deviceClock` do envelope offline, que mantêm só o formato e ficam fora da checagem de faixa, para o comando fora do plausível ser `REJECTED DEVICE_TIME_INVALID` por comando, sem derrubar o lote); `LocalTime` só aceita `HH:mm` ou `HH:mm:ss` (duas casas, sem fração, zona nem `24:00`); e número fracionário num campo inteiro (`Int`, `Long`, `Short`: `7.5`, `7.0`, `7e0`) e, num UUID, qualquer texto fora da forma canônica de 36 caracteres (`""`, texto em branco, espaço nas pontas, a forma base64) dão `400 VALIDATION_FAILED` com `INVALID_FORMAT` no campo (com o caminho, como `credits[0].credits`), em vez de truncar ou virar `null`; o mesmo vale para o texto vazio ou em branco num `Int`, `Long`, `Short` ou `Boolean`, anulável ou não (rodada de correção final da M6 E20). D4: o inteiro em texto (`"7"`) segue aceito como antes. Campo de tipo primitivo (`Int`, `Long`, `Boolean`… não anulável e sem valor padrão no Kotlin) ausente ou `null` no corpo é "sem valor" como nos demais tipos: dá `400 VALIDATION_FAILED` com `REQUIRED` no campo (M6 E20; antes saía `INVALID_FORMAT`), e o `""` nele segue `INVALID_FORMAT`; no payload offline, segue `REJECTED COMMAND_PAYLOAD_INVALID`. |
| Documentos impressos | Decisão M5 E11 (D-E11-9): um documento do módulo dono é um subrecurso do recurso, com duas rotas: `GET …/<documento>/pdf` (`200 application/pdf`, `format: binary`, `Content-Disposition: attachment`, `Cache-Control: no-store`) e `POST …/<documento>/print` (`@Idempotent`, corpo `PrintDocumentRequest {printerId}`, `202` com `PrintJobAccepted {printJobId}`). Sem negociação por `Accept` no mesmo caminho (um `operationId` por operação); um erro do `GET …/pdf` sai em `application/problem+json` mesmo com `Accept: application/pdf`. Cada dono confere a própria permissão (D2), e o `printing` não confere nenhuma. |
| Documentação | Swagger UI só fora de produção |

---

## 8. Segurança

### 8.1 Autenticação

- O login (`POST /auth/login`) recebe login, senha e dados do dispositivo. Devolve:
  - um **access token JWT** de 15 min, assinado pelo próprio servidor em **RS256** com `kid` e validado pelo Spring Security Resource Server. O par de chaves RSA vem de variável de ambiente (`ZENY_JWT_KEYS`/`ZENY_JWT_ACTIVE_KEY_ID`), sem valor padrão; todas as chaves configuradas valem na validação, pelo `kid`, e só a ativa assina, o que permite a rotação. A validação aceita só RS256 e `kid` conhecido. O token leva só `sub` (id do usuário), `sid` (id da sessão), as datas e, quando for o caso, a troca de senha pendente;
  - um **refresh token** opaco, com 30 dias de validade deslizante e **rotação a cada uso**. Ele fica armazenado como hash (SHA-256) e vinculado a uma `DeviceSession`; um novo login no mesmo dispositivo encerra a sessão anterior dele.
- Detecção de reuso: um refresh token usado duas vezes revoga a sessão inteira, inclusive o refresh mais novo.
- Revogar uma sessão ou desativar o usuário bloqueia o próximo refresh. O access token expira em no máximo 15 min.
- Senha e PIN são guardados com **Argon2id**. Login e PIN têm limite de tentativas com bloqueio progressivo. O login é comparado sem diferenciar maiúsculas.
- O ator corrente (usuário e sessão de dispositivo) chega aos módulos pela porta `CurrentActor` do `shared`, implementada por `iam`, e vai para o MDC dos logs.
- O agente de impressão e integrações de entrada usam **credenciais de serviço** próprias, com permissões mínimas.
  - A credencial de serviço é uma porta do `shared` (M5 E10, D-E10-1): cada módulo implementa um `ServiceCredentialRealm` (`name`, `pathPrefix`, `openApiScheme` e `authenticate(token): ServicePrincipal?`), e o `ServicePrincipal` leva o realm, o id e um `credentialStamp` opaco que muda quando a credencial é trocada. A `SecurityConfiguration` monta sempre a cadeia `serviceSecurityFilterChain`, ordenada antes da de usuário, com um matcher por prefixo de realm (sem realm, o matcher nunca casa). O filtro escolhe o realm pelo mesmo matcher, lê só `Authorization: Bearer` e, sem token ou com token recusado, responde `401 UNAUTHENTICATED` (RFC 9457, `WWW-Authenticate: Bearer`); não há sessão, CSRF, Basic nem formulário. Um JWT de usuário num caminho de realm é recusado, e um token de realm fora do prefixo cai na cadeia de usuário e também é recusado. O prefixo é validado como literal na partida (sem `?`, `..`, `#`, espaço ou curinga), e a partida falha se dois prefixos se sobrepõem. Uma falha de infraestrutura ao autenticar vira `500` genérico, nunca `401`. O contrato OpenAPI aplica o esquema de cada realm aos caminhos do prefixo dele. Alternativa descartada: a cadeia dentro do `printing`, que duplicaria o `ProblemWriter` (interno do `shared`) e espalharia configuração de segurança por um módulo de plataforma.
  - **Token do agente de impressão** (`printAgentToken`, só em `/api/v1/print-agents/me/`): `zpa_` mais 32 bytes de `SecureRandom` em base64url, guardado só como SHA-256 em hex. Aparece uma vez, na criação e na rotação do agente (`Cache-Control: no-store`, sem `@Idempotent`, porque a resposta guardada teria o token em claro). A rotação invalida o anterior na hora, e a desativação apaga o hash. O `credentialStamp` é o contador `token_generation`, que sobe a cada emissão. O realm recusa sem consulta o token sem o prefixo `zpa_` e grava o contato (`last_seen_at`, no máximo uma vez por minuto) numa transação curta, fora do versionamento do cadastro e da trilha, por ser registro técnico como a sessão de dispositivo do `iam`.
  - **Segredo do webhook de pagamento** (`paymentsWebhookToken`, realm `payments-webhook`, só em `/api/v1/payments/webhooks/`; M7 E02): `zpw_` mais 32 bytes de `SecureRandom` em base64url, gerado pelo servidor em `POST /api/v1/payment-providers/{code}/settings/webhook-secret` (`payments.settings.manage`, `If-Match`, `201` com o segredo e o `ETag` novo, `Cache-Control: no-store`, sem `@Idempotent`, pelo mesmo motivo do `zpa_`). Fica só como SHA-256 em hex (único) em `payments.provider_settings`, com um `webhook_credential_id` (UUID novo a cada geração, que é o id do `ServicePrincipal`) e a `webhook_secret_generation` (o `credentialStamp`). Nunca vai a log, trilha, exceção nem resposta posterior: a configuração só diz `webhookSecretSet`. Gerar de novo invalida o anterior na hora, e o `clear-credentials` também apaga o segredo do webhook; trocar de ambiente não o invalida (o aviso só dispara a consulta no ambiente vigente). O realm recusa sem consulta o token sem o prefixo `zpw_`; a `application` resolve o `webhook_credential_id` para o código do provedor e o compara com o `{code}` do caminho (outro provedor: `403 ACCESS_DENIED`, sem efeito). O corpo é limitado a 16 KiB **na aplicação** (`413 PAYLOAD_TOO_LARGE`, lido no máximo até o limite, com ou sem `Content-Length`); o proxy do compose (Caddy) ainda não limita o corpo, o que fica para a E12 (gate do M7).

### 8.2 Autorização

- O **catálogo de permissões** é uma estrutura em código, por módulo, com código, escopos suportados, se é sensível e as chaves de limite: cada módulo publica um bean `ModulePermissions` (`shared`) com as suas `PermissionDefinition`. No boot, o `iam` o sincroniza com a tabela `iam.permission`, para o admin compor roles: as novas entram, as alteradas são regravadas e as que saíram do código ficam obsoletas e deixam de conceder acesso (a linha e as concessões continuam, e voltam a valer se a permissão voltar ao código).
- Os **modelos de role** da SPEC §3.1 (`RoleTemplate`) são criados no mesmo boot. O Administrador é a role de sistema: recebe sozinho todas as permissões, no escopo mais amplo e sem teto, e não aceita edição. Os outros modelos recebem as concessões que cada permissão sugere (`PermissionDefinition.templates`) só enquanto o administrador não os editar (H5 do roadmap do M1).
- As **permissões efetivas** do usuário (união das roles ativas: escopo mais amplo e, por chave, maior limite; usuário inativo não tem nenhuma) ficam em cache e são invalidadas por versão quando roles ou usuário mudam. A versão fica no banco (`iam.authorization_version`) e é trocada por triggers, na mesma transação, a cada mudança em permissão, role, concessão, limite, atribuição ou no estado ativo do usuário; cada checagem compara a versão do cache com a do banco, e uma versão nova nunca repete uma antiga (vem de uma sequence, que não volta em rollback). Elas não vão dentro do JWT, para que a mudança valha na hora.
- A versão é trocada uma vez por comando nas tabelas de permissão, role, concessão, limite e atribuição (triggers `FOR EACH STATEMENT`) e por linha quando muda o estado ativo de um usuário. Toda escrita de autorização da aplicação trava primeiro essa linha (`SELECT … FOR UPDATE`): as travas saem sempre na mesma ordem, sem deadlock, e as escritas ficam em fila.
- **Delegação (RF-ACS-09):** ninguém concede o que não tem. Toda concessão que passa a valer, numa role criada, editada (inclusive a própria), duplicada ou reativada, ou numa role atribuída a um usuário, precisa estar coberta pelas permissões efetivas de quem age: mesma permissão, escopo ao menos tão amplo e limite ao menos tão alto. Como a permissão efetiva é a união das roles, confere-se também a união resultante de cada usuário afetado: toda permissão que a operação amplia (nova, escopo mais amplo ou limite maior) precisa estar coberta inteira por quem age; o que já existia e não é ampliado não bloqueia. Redefinir a senha ou o PIN de alguém e reativá-lo exigem cobrir as permissões de todas as roles dele, ativas ou não. Só um administrador (quem tem a role de sistema) gere administradores e dá ou tira essa role, e o último administrador ativo não é desativado nem perde a role. Desativar um usuário revoga todas as sessões dele; usuários e roles nunca são apagados.
- A checagem acontece na camada `application`, com `authz.require("housekeeping.task.complete", resource)`, pela porta `Authorization` do `shared`, implementada por `iam`; nenhum módulo importa `iam` para isso. Sem a permissão, `403 PERMISSION_DENIED`.
- **Escopo `OWN`** é aplicado como filtro nas consultas (ex.: `assignee_id = :currentUser`, por `authz.scopeFilter(...)`) e como checagem de posse nos comandos (`authz.require(permissão, recurso)`; recurso alheio, `403 RESOURCE_OUT_OF_SCOPE`).
- **Limites** (ex.: `rates.discount.maxPercent`) são lidos do contexto de autorização (`authz.limit(...)`) e validados no domínio. Uma concessão sem valor para uma chave vale teto zero.
- **Step-up**: ver §6.3. A porta `Authorization.requireOrApproval(SensitiveAction, token)` do `shared` decide: com a permissão (escopo e limite), passa; numa permissão sensível sem ela, `403 APPROVAL_REQUIRED` com `action`, `permission`, `resourceRef` e, se houver, `limit`; com o `X-Approval-Token`, consome o token na transação do caso de uso. O token vale uma vez, por 2 min, para o mesmo solicitante na mesma sessão de dispositivo e a mesma ação, permissão, recurso e valor de limite; no uso, o aprovador precisa ainda ter a permissão (escopo e limite). O PIN errado tem bloqueio progressivo próprio, separado do login. O `Approval` é persistido (*append-only*, como a trilha) e referenciado pelas entradas de auditoria da ação aprovada; as regras de delegação continuam conferidas contra o solicitante.

### 8.3 Dados e privacidade

- **Cifragem em nível de campo** (AES-GCM, chave fora do banco, com identificador de chave para rotação) em:
  - credenciais de integrações;
  - dados sensíveis da FNRH;
  - número de documento;
  - restrições alimentares e descrição de gênero do hóspede (M5 E15).
- **Busca em coluna cifrada** só por **índice cego** (M3 E01): HMAC-SHA256 do valor normalizado com chave derivada por HKDF de cada chave do anel (porta `BlindIndex` do `shared`), gravado com o id da chave; a busca procura o hash calculado com cada chave do anel, então a rotação segue a do anel sem segredo novo e nenhuma busca decifra a tabela. As consultas devolvem o documento mascarado, pelo sufixo guardado em claro (nenhuma listagem decifra); o número inteiro sai só por uma ação própria, com permissão e cada acesso na trilha. Na rotação, o `GuestDocumentRekeyJob` re-cifra e reindexa os documentos de hóspede ainda na chave antiga antes de ela sair do anel; os demais valores cifrados (dados sensíveis da FNRH, restrições alimentares, descrição de gênero, nome original dos anexos, token de push, anexos sensíveis no bucket, configuração da FNRH, credencial dos provedores de pagamento integrados (`payments.provider_settings`, M7 E01), conteúdo dos jobs de impressão) ainda não têm job (pendência da M8 E15).
- O **conteúdo dos jobs de impressão** (M5 E10) é cifrado pelo `ContentCipher`, com o id do job como dado associado, e guardado só no schema `printing`, na coluna `content`. Como a rotação de chave do anel ainda não o re-cifra, ele entra na pendência da M8 E15; na prática o conteúdo dura até cerca de 48 h (até `zeny.printing.pending-ttl` para o job terminar, mais `zeny.printing.content-retention` depois do fim, e os ciclos de reenvio e confirmação no meio), porque é apagado `content-retention` depois do fim do job (§14).
- Anexos sensíveis são cifrados no armazenamento e servidos por URL assinada de curta duração. **Todo acesso é auditado.**
- **LGPD**:
  - um job expurga dados sensíveis da FNRH no prazo da Q-07, antes da inauguração (RN-19, M8 E16), e outro anonimiza perfis vencidos (RN-20, M10 E13);
  - exportar os dados de um titular gera um pacote auditado.
- **PCI-DSS**: o servidor nunca recebe número de cartão. A captura acontece no terminal (TEF/Smart POS) ou no componente do provedor, e o servidor guarda só token, bandeira e 4 últimos dígitos. Como defesa, o texto dos corpos de pagamento e de conta que parece um PAN (13 a 19 dígitos com Luhn, também seguido de CVV) é recusado com `400 CARD_NUMBER_NOT_ACCEPTED` antes de qualquer gravação (§7, M7 E21), e o log o mascara (§16).
- A **auditoria** fica numa tabela *append-only* (`audit.audit_entry`): o papel do banco da aplicação só tem `SELECT` e `INSERT` nela, e a partida recusa um papel que possa alterá-la (§11). Os valores antes e depois nunca levam senha, PIN, token, hash nem valor decifrado: os retratos de cada módulo os omitem e a trilha mascara o que escapar, pelo nome da propriedade, pela anotação `@AuditMasked` e pelo formato do valor (texto cifrado, hash, JWT).

---

## 9. Offline e sincronização

**Escopo offline**: tarefas de governança, checklists, ordens de serviço, achados, danos e troca de enxoval. Recepção, contas e PDV exigem conexão.

**Download** (`GET /api/v1/sync/changes?cursor=…`):

- Devolve tudo o que o usuário pode ver no escopo offline e que mudou desde o cursor:
  - as próprias tarefas e OS;
  - UHs (número e status, sem dados pessoais — RN-13);
  - versões de checklist aplicáveis;
  - catálogos (insumos ligados a ações, tipos de enxoval).
- O cursor é um número de sequência global de alterações (`change_seq`) gravado nas tabelas sincronizáveis. Exclusões viajam como *tombstones*.
- A fonte `housekeeping-tasks` (M6 E19, permissão `housekeeping.tasks.execute`) entrega as tarefas abertas (`ASSIGNED`, `IN_PROGRESS`, `PAUSED`, `REJECTED`, `REFUSED`), de qualquer data, com a `version` que é o `ETag` online; com `OWN`, só as da camareira vinculada ao usuário. Sem `notes` nem dado de hóspede ou de reserva (RN-13). A tarefa que deixa de ser aberta vira *tombstone*; a que sai da camareira (reatribuída ou retirada na publicação do plano) vai como *tombstone* só ao usuário dela, e quem tem `ALL` continua com a tarefa. A troca do vínculo usuário ↔ colaborador no `staff` não reenvia o feed. Desde a M6 E05 (D7), cada item leva também `rejectedItems` (as chaves reprovadas da última inspeção reprovada da tarefa) e `inspectionChecklistVersionId` (a versão do checklist de inspeção dela), para o aparelho da camareira exibir os itens da tarefa `REJECTED`; sem reprovação, vazia e nula.
- A fonte `housekeeping-inspections` (M6 E05, D7, permissão `housekeeping.inspections.perform`, só `ALL`) entrega ao inspetor as tarefas `AWAITING_INSPECTION`, de qualquer data, com a `version` que é o `ETag` online (o início da inspeção a sobe), a UH ou área, o tipo de limpeza, a data e o `checklistExecutionId` da limpeza. Sem `notes` nem dado de hóspede ou de reserva (RN-13). A tarefa que deixa de aguardar inspeção (aprovada, reprovada) vira *tombstone* derivado da linha. A camareira não recebe a fonte.
- A fonte `maintenance-work-orders` (M6 E08, D4, permissão `maintenance.workorders.manage`) entrega ao técnico as OS não finais (com `OWN`, as que ele abriu ou de que é responsável), com número, local (ids, número da UH e nome da área, que podem ficar defasados após renomear), categoria, prioridade, status, descrição (exceção registrada à regra de não levar texto livre ao feed: o técnico precisa dela; na OS por checklist ela inclui a observação da resposta, cujo campo avisa para não escrever dado de hóspede), responsável e prazo; sem motivo da espera, observações, notas, terceiro nem custos. A OS final vira *tombstone*; a troca de responsável manda *tombstone* ao anterior (`leftScopeOf`), salvo se ele abriu a OS. Os comandos `maintenance.open-work-order` (`commandId` = id da OS), `start-`, `hold-`, `resume-` e `complete-work-order` e `add-work-order-note` (`commandId` = id da observação) passam pelos casos de uso online, com instante `max(occurredAt corrigido, updatedAt)` e trilha `-offline`; concluir libera o bloqueio da UH como o online; o offline não abre bloqueio nem cancela (exigem step-up online); recusa vira `REJECTED` com o código do online, sem registro de conflito.

**Upload** (`POST /api/v1/sync/commands`):

- Lote ordenado de comandos `{commandId (UUIDv7), type, payload, occurredAt, deviceClock}`.
- O servidor processa em ordem, com **idempotência por `commandId`** registrada em tabela.
- Devolve o resultado de cada comando: aplicado, rejeitado com motivo, ou aplicado com alerta.

**Conflitos**: o servidor decide, mas registra os fatos ocorridos.

- Se a tarefa concluída offline foi reatribuída ou cancelada, a execução é registrada e sinalizada para a governanta (RN-22).
- Registros criados offline (achados, OS) usam o UUID do cliente como ID.
- Achados e danos (M6 E06, D6) entram pelos comandos `housekeeping.report-lost-found` e `housekeeping.report-damage` (§6.2), sem fonte de download: o aparelho só envia. A revisão, a cobrança e o destino ficam online. O custo estimado do dano passa pela entrada estrita: em número JSON ou com mais de 2 casas, `REJECTED COMMAND_PAYLOAD_INVALID`.

**Relógio**: o servidor calcula a defasagem do dispositivo no início de cada sincronização e corrige o `occurredAt` dentro de uma tolerância configurada.

**Implementação**: o `shared` define a interface `OfflineCommandHandler`. Cada módulo registra os handlers dos seus comandos, de modo que o `sync` não depende dos módulos.

**Cursor sem perda** (decidido pelo usuário no M2 E05, H6): `change_seq` (sequence `shared.change_seq`) e `change_xid` (`xid8`) são gravados por um trigger por tabela sincronizável, criado pelo módulo com a função genérica `shared.mark_offline_change()`. Como a sequence não segue a ordem de commit, o download serve só linhas de transações terminadas (`change_xid < pg_snapshot_xmin(pg_current_snapshot())`), em ordem `(change_xid, change_seq)`, e o cursor opaco leva essa posição. Uma transação de escrita parada atrasa o download sem perder nada; `idle_in_transaction_session_timeout` limita o atraso. A transação de uma etapa do fechamento (M8 E20) é a exceção ao limite de 60 s: ela já tem xid desde o `FOR NO KEY UPDATE` de `endofday.run`, então segura o download de **todas** as fontes, para todos os aparelhos, enquanto dura, até o teto de 30 min, mesmo sem escrever em tabela sincronizável. As fontes (`OfflineChangeSource`) também são registradas pelos módulos.

---

## 10. Tempo real

- Endpoint `GET /api/v1/stream?topics=rooms,housekeeping,tasks,tabs,production,notifications,end-of-day`, via SSE.
- O payload é mínimo (`type`, `id`, `version`): o cliente aplica a mudança ou rebusca o recurso.
- Os eventos são filtrados por permissão e escopo do usuário conectado.
- O tópico `notifications` é pessoal: não exige permissão, e cada usuário recebe só as mensagens das próprias notificações.
- O tópico `housekeeping` (M6 E03, D9-E03) exige `housekeeping.tasks.read`. Leva `housekeeping.assignment-plan` (o `id` e a versão do plano do dia) só na publicação do plano; a sugestão e o ajuste não publicam. Leva também `housekeeping.task` (o `id` e a versão nova da tarefa) a cada transição da execução (M6 E04, D8): `start`, `pause`, `resume`, `refuse`, `retry` e `complete`; a ação recusada não publica, e a mensagem não traz `notes` nem dado de hóspede. Desde a M6 E19 (D4), leva também `housekeeping.task` quando um comando offline de uma ex-dona marca o conflito na tarefa (`hasConflict`, a versão sobe), só na primeira marca; os conflitos seguintes da mesma tarefa não mudam a linha e não publicam. Desde a M6 E05, leva também `housekeeping.task` no início da inspeção (a tarefa segue `AWAITING_INSPECTION`, mas a versão sobe) e na conclusão (`AWAITING_INSPECTION → DONE` na aprovação, `AWAITING_INSPECTION → REJECTED` na reprovação), online ou pelos comandos offline `housekeeping.start-inspection` e `housekeeping.complete-inspection`; a UH pronta chega pela mensagem `rooms.room-status` do tópico `rooms`. A camareira não recebe o tópico: o modelo Camareira não tem `housekeeping.tasks.read` (D2 da E04) e lê as próprias tarefas pela fonte offline (M6 E19).
- Reconexão com `Last-Event-ID`, a partir de um buffer circular em memória. Se o ID já saiu do buffer, o servidor responde `reset` e o cliente recarrega.
- O broadcaster roda em processo, já que há uma única instância. Se um dia houver mais de uma, o caminho é PostgreSQL `LISTEN/NOTIFY`.
- **Segundo SSE, o do agente de impressão** (M5 E10): `GET /api/v1/print-agents/me/jobs/stream`, autenticado pelo token do agente (§8.1). Ele **não usa o broadcaster em processo**: o `Last-Event-ID` é a posição persistida do job (sem buffer em memória) e cada conexão consulta a fila no banco a cada `zeny.printing.delivery-poll-interval` (1 s): a entrega e a reivindicação (`FOR UPDATE SKIP LOCKED`) valem com uma ou várias instâncias, mas o registro de conexões (um stream por agente, o limite de long-polls, o despejo e o encerramento na parada) fica em memória e vale por instância. Alternativas descartadas: um sinal em memória no `afterCommit` com consulta de segurança (dois caminhos de entrega para testar, sem ganho para um hotel) e o `LISTEN/NOTIFY` (peça nova de runtime e conexão dedicada). O formato do evento e o protocolo estão em §14.

---

## 11. Persistência e convenções de dados

**Organização**

- Um banco PostgreSQL com **um schema por módulo**.
- **Sem FK entre schemas**: a referência é por ID, e a integridade entre módulos fica a cargo da aplicação e dos eventos. Dentro do schema, FKs normais.

**Identificadores e tipos**

- Chaves `uuid` (v7). Números legíveis vêm de *sequences* próprias.
- Dinheiro em `numeric(14,2)` com tipo `Money` no domínio. Percentuais em `numeric(7,4)`.
- Instantes em `timestamptz` (UTC); datas de negócio em `date`; períodos de estadia em `daterange`. O alcance do PostgreSQL é menor que o do Java: `timestamptz` vai de 4714-11-24 a.C. (ano ISO −4713) a 294276 d.C., e `date` do mesmo início a 5874897 d.C. O piso efetivo é `-4712-01-01`: o pgjdbc envia como `-infinity`, sem erro, qualquer data ou instante anterior a esse dia. O alcance usado pelo projeto fica em `com.zeny.hotel.shared.StorableRange` (`-4712-01-01` a `+5874897-12-31` nas datas e a `+294276-12-31T23:59:59.999999Z` nos instantes, extremos inclusivos). Valor de fora que chega a uma consulta sem passar por regra de negócio, como a chave do cursor (§7), é recusado antes do banco: senão a consulta falha com 500 ou, abaixo do piso, devolve um resultado errado em silêncio.

**Garantias no banco**

- **UH em dobro é impossível no banco**: `EXCLUDE USING gist (room_id WITH =, stay WITH &&)` sobre as alocações ativas (requer `btree_gist`).
  - Em `reservations.room_assignment` (M4 E10): `room_assignment_overlap_ex EXCLUDE USING gist (room_id WITH =, slots WITH &&) WHERE (released_at IS NULL)`, com `slots` em meios-dias (o pernoite `[2·chegada+1, 2·saída)`, o day use `[2·data, 2·data+1)`): a saída de uma reserva e a chegada de outra no mesmo dia não conflitam, e o day use só conflita com a estadia que atravessa a data e com outro day use (H5). O `stay` (`daterange`) fica para leitura e para cruzar com os OOO. A alocação solta (desalocada, realocada, de reserva cancelada ou expirada) continua gravada e não bloqueia a UH; gatilhos adiados garantem que só reserva ativa tem alocação ativa. A violação (`23P01`) vira o mesmo `409 ROOM_ALREADY_ASSIGNED` da aplicação.
  - Quem grava uma alocação toma antes uma trava consultiva por UH, a mesma do listener de `OutOfOrderChanged` que marca as reservas alocadas atingidas por um OOO ("requer realocação", RN-07): o OOO confirmado no meio é visto por um dos dois.
- **Disponibilidade**: contadores `reservations.room_type_inventory(room_type_id, stay_date, total, sold, blocked, out_of_order, overbooking_limit)`, mantidos da data operacional até 730 dias à frente.
  - `sold` e `blocked` são atualizados na mesma transação da reserva ou do bloqueio, com `SELECT … FOR UPDATE` nas datas envolvidas, sempre em ordem de (tipo, data). Isso evita overbooking em reservas simultâneas, inclusive as vindas do channel manager, e nunca dá deadlock.
  - `total` e `out_of_order` **não** mudam na transação do cadastro de UH nem na do OOO: o `reservations` escuta `RoomRegistryChanged` e `OutOfOrderChanged` (outbox) e **refaz** as datas afetadas a partir da `RoomsApi`, a fonte da verdade (H4 e H10 do roadmap do M4). Refazer nunca soma deltas, então o evento reentregue não muda o resultado; a janela de segundos entre o commit do OOO e o listener é aceita, e o job do horizonte e a recontagem reparam uma publicação perdida.
  - O limite de overbooking por tipo e data nasce zero (Q-09) e só muda por um endpoint com permissão. O disponível (`total − sold − blocked − out_of_order + overbooking_limit`) pode ficar negativo quando uma UH é desativada ou entra em OOO depois das vendas: a data aparece como sobrevendida.
- **Lançamento nunca cai numa data já fechada** (RF-FEC-05; previsto pelo H5 do M6, M6 E11): todo lançamento, pagamento, devolução, transferência, caução, reabertura e encerramento de conta do `billing` carimba a data operacional sob `FOR SHARE` de `hotel.business_day`; o avanço espera.
  - A data vem de `HotelApi.lockBusinessDate()`: consulta escalar nativa (`SELECT business_date FROM hotel.business_day FOR SHARE`), nunca pela entidade, que, já carregada na sessão, traria a data velha. Ela exige a transação de escrita de quem lança (sem ela, ou só de leitura, `IllegalStateException`), e a trava vale até o commit dela.
  - O avanço da data (`advanceBusinessDate`, `FOR UPDATE` na mesma linha) espera todas as travas `FOR SHARE` em curso; quem trava depois do avanço confirmado lê a data nova. Não há ciclo de espera: o avanço só trava `hotel.business_day` (e a linha da execução do fechamento, que nenhum lançamento trava), e as travas `FOR SHARE` são compatíveis entre si, qualquer que seja a ordem conta → data ou data → conta de quem lança. Travas `FOR SHARE` pedidas enquanto o avanço espera também são atendidas (o PostgreSQL não as enfileira atrás do `FOR UPDATE`); por isso o prazo do avanço fica na etapa `advance-business-date` do fechamento (`statement_timeout` de 30 s e `lock_timeout` de 10 s), que falha e fica retomável em vez de esperar sem fim. A abertura, os movimentos (sangria, suprimento) e o fechamento de turno de caixa, e o encerramento de conta, também travam a data por `lockBusinessDate`.
  - Alternativa descartada: conferir no commit se a data foi fechada e recusar o lançamento. Detecta mais tarde, custa mais (o trabalho todo é refeito) e falha o pedido do usuário em vez de esperá-lo.
- **Espera máxima por trava: `lock_timeout` de 10 s em toda conexão da aplicação** (D1 do plano da M6 E21). Antes, só o `endofday` limitava a espera (`SET LOCAL`), e uma requisição presa atrás de uma transação longa esperava sem limite, segurando uma das conexões do pool (o `connection-timeout` do Hikari é 5 s). Agora o pool abre cada sessão com `lock_timeout = 10s`, pelo parâmetro de partida `options=-c lock_timeout=10s` em `spring.datasource.hikari.data-source-properties` (`application.yaml`): é o valor padrão da sessão, que um `RESET` não desfaz, e um `SET LOCAL` (como os do `endofday`) vale por cima na transação. 10 s é o mesmo prazo do avanço da data (acima). Esgotado o prazo, o comando falha com `55P03`, que na API vira `409 CONCURRENT_UPDATE` (§7, linha "Concorrência"). Consequências: a etapa do fechamento que esperar mais de 10 s por uma trava falha e fica retomável (no item, vira pendência), como já acontecia com o `55P03` do `endofday`; as travas consultivas (`pg_advisory_xact_lock`) também passam pelo `lock_timeout`; num ouvinte do Modulith, a falha vira publicação reprocessada; num job, sai pelo agendador do `shared` (M6 E18). O Flyway **não** herda o prazo: com `spring.flyway.user`, o Spring Boot 4.1 monta para ele um `SimpleDriverDataSource` próprio (`DataSourceBuilder.derivedFrom(...)`, que copia só URL, driver, usuário e senha, ou `DataSourceBuilder.create()` com `spring.flyway.url`), sem as `data-source-properties` nem a inicialização do pool; as migrações seguem sem `lock_timeout`, como antes (o `ConcurrentUpdateApiTest` confere os dois lados). Alternativas descartadas: não definir (a espera segue sem limite) e um `SET LOCAL` por caso de uso (cada módulo teria de lembrar); entre `connection-init-sql` e o parâmetro de partida, ficou o parâmetro, que sobrevive a um `RESET ALL`.
- **Dois papéis no banco** (H4 do roadmap do M1): o **dono dos schemas** (`ZENY_DB_MIGRATION_*`) é usado só pelo Flyway; a aplicação conecta com um **papel restrito** (`ZENY_DB_*`), criado fora das migrações (script de inicialização do `db` no compose e nos testes, passo manual numa implantação), sem senha no repositório. As migrações só concedem privilégios a ele (DML por schema, com `ALTER DEFAULT PRIVILEGES` para as tabelas futuras), pelo placeholder `${app_role}`; ele não executa DDL, não cria tabelas temporárias (o `TEMPORARY` do banco sai de `PUBLIC`) nem é dono de nada. Tabelas *append-only* recebem só `SELECT, INSERT` e são declaradas pelo módulo (`AppendOnlyTables`); a partida (`DatabaseRoleGuard`) recusa o papel que for superusuário, puder criar objetos (inclusive schemas e tabelas temporárias), for dono de tabela de módulo ou puder alterar uma tabela *append-only* (inclusive por `UPDATE` de coluna).
- **Imutabilidade financeira** (RN-03): tabelas de lançamentos e pagamentos sem `UPDATE`/`DELETE` para o usuário da aplicação, pela mesma regra dos dois papéis; estornos são novas linhas.
- Exclusão física só para dados transitórios. Entidades de negócio usam status (inativo, cancelado).

**Migrações**

- Flyway, com uma pasta por módulo e versão por timestamp (`V2026_10_09_1200__…`), o que evita colisão entre módulos. Roda com o dono dos schemas; cada pasta concede ao papel da aplicação os privilégios do seu schema.

**Leitura para relatórios**

- Cada módulo publica **views SQL de leitura** (`<schema>.report_*`) como parte da sua API.
- O `reporting` consulta só essas views, nunca as tabelas internas. Assim ele não depende dos módulos em tempo de compilação.

---

## 12. Integrações

Cada integração segue o mesmo padrão:

- **porta** (interface no módulo) com **adaptador** por provedor;
- **outbox** para envios;
- **idempotência** nos recebimentos;
- **retry** com backoff exponencial;
- **log de integração** com payload redigido de dados sensíveis;
- **painel de saúde**, alimentado por um endpoint de status e por métricas.

Regras que a FNRH (M5 E07 e E08) provou e que valem para toda integração:

- **Resultado incerto:** timeout de leitura numa escrita não diz se o provedor gravou. Nunca se repete às cegas: reenvio só com a mesma referência idempotente do provedor ou depois de conciliar pela consulta. A conciliação ambígua (mais de um casamento, ou resposta sem o campo esperado) falha fechado. Antes de cada escrita que cria recurso, a marca de **escrita em curso** é gravada em transação própria e só some quando o id remoto é gravado: uma queda entre a resposta e a gravação leva à conciliação, nunca a um segundo envio. A marca vale para o recurso, não só para o pedido que a ligou (qualquer pedido do mesmo recurso concilia antes de criar).
- **Envio assíncrono por pedido:** o evento só grava o pedido (idempotente por recurso, operação e evento); um job com ShedLock envia fora de transação, em ordem causal por recurso (a versão do agregado no evento), com retry de backoff limitado, e cada passo age sobre o estado atual, não sobre a ordem de chegada. Falha que o retry não resolve fica parada e visível, com reenvio e **encerramento manual** (o encerrado não segura a fila); o resultado é gravado mesmo se o alerta falhar.
- **Registro de integração** em tabela *append-only* sem texto livre do provedor, porque ela não admite expurgo; a mensagem saneada vai só para o log e para a exceção, sem causa encadeada. Nos pagamentos (M7 E01) nem isso: nenhum texto do provedor vai ao log nem à exceção, que levam só a falha estável, o status HTTP e a operação, porque o provedor pode ecoar o cabeçalho `Authorization` ou o nome do pagador, e um saneador não os reconhece.
- **Credencial** (usuário e senha) cifrada em repouso, nunca na trilha nem nos logs (nem o usuário) e removível por uma ação com trilha. **Na API, o segredo é a senha:** ela nunca é devolvida, e a resposta só diz se há uma gravada (na FNRH, `passwordSet`). O usuário da integração pode voltar na resposta da configuração, que só quem administra a integração lê (na FNRH, `GET` e `PUT /api/v1/fnrh/settings`, com `fnrh.settings.manage`, só do Administrador), para ele conferir qual conta está configurada (decisão do usuário, 2026-11-12, que encerra a divergência registrada na M5 E16 sobre `FnrhSettingsResponse.username`; alternativa descartada: mascarar ou tirar o usuário da resposta, que mudaria o contrato sem proteger um segredo). A forma dessa ação vale para toda integração: `POST …/clear-credentials` com `If-Match`, sem `Idempotency-Key`; apaga a credencial e desliga a integração, mantendo o ambiente e o que não é credencial; repetir é `200` e mantém o `ETag`; religar exige credencial nova; a trilha não leva segredo nem usuário. A M5 E16 (`POST /api/v1/fnrh/settings/clear-credentials`) é a primeira a segui-la. O administrador escolhe o ambiente, as URLs ficam em propriedade, e trocar de ambiente pede a credencial de novo.
- **Falha** alerta por chamada direta a `notifications`, com o tipo `notifications.integration-failure` e sem dado pessoal. A readiness nunca depende de provedor externo.
- **Webhook de entrada** (M7 E02, revisão humana delegada ao orquestrador e revisável; a E06 e a M8 E08 o repetem): o webhook é só um **gatilho autenticado**, nunca a prova.
  - **Realm por integração** (§8.1), com segredo **gerado pelo servidor** e guardado só em hash; o principal leva o id da credencial, que a `application` resolve para a integração do caminho (outra: `403`).
  - **O corpo é só um aviso:** entrada estrita (§7), só os identificadores que apontam o recurso (no Pix, `pix[].txid`), com teto de itens e de tamanho; nunca vai a log nem trilha. A resposta não revela se o recurso existe (`204` com o corpo válido).
  - **A confirmação vem da consulta** ao provedor pela porta, pelo mesmo caminho do polling: nada é confirmado pelo que o corpo diz.
  - **Assíncrono com fallback pelo job:** numa transação curta, marca "verificar já" nos recursos avisados e responde; depois que ela retorna (nunca num `afterCommit`), despacha as verificações para um executor limitado (`defaultCandidate = false`, §13), que descarta o excedente com log; o job da integração atende o que ficou marcado, mesmo com o polling desligado.
  - *Alternativas descartadas:* confiar no corpo assinado pelo provedor (o corpo nunca confirma: H3 do M7); mTLS no proxy (o servidor local não tem portas abertas nem certificado de cliente por provedor, e o esquema muda por PSP; um PSP que o exija mexe na cadeia do `shared`, E09); a consulta síncrona dentro da requisição, sem limite (até 50 consultas ao PSP por aviso: amplificação e o prazo do PSP estourado).

Os testes de contrato usam WireMock.

| Integração | Módulo | Saída | Entrada | Funciona com servidor local sem portas abertas? |
|---|---|---|---|---|
| Channel manager | `distribution` | ARI incremental | Reservas por **pull periódico** (padrão) ou webhook | Sim, em modo pull. HotelRunner suporta pull; Omnibees, a confirmar. |
| FNRH (Serpro) | `fnrh` | REST, Basic Auth; header `cpf_solicitante` só nas operações de pessoa e de hospedagem completa (API v2.4, levantamento em `docs/fnrh/api-fnrh-v2.4.md`) | — | Sim (só saída) |
| Middleware fiscal | `fiscal` | Emissão e cancelamento | Status por webhook **ou polling** | Sim, com polling |
| PSP Pix | `payments` | Cobrança (`cob`/`cobv`) e devolução | Confirmação por webhook **ou consulta periódica** da cobrança | Sim, com polling (confirmação mais lenta). Webhook pede túnel. |
| Cartão — TEF | `payments` + cliente | O servidor cria o `PaymentIntent`; o cliente desktop/PDV executa o TEF pela biblioteca local (SiTef/PayGo) e reporta o resultado | — | Sim |
| Cartão — Smart POS | `payments` | Pedido enviado ao terminal pela API em nuvem do adquirente, quando houver | Resultado por webhook/polling | Sim, com polling |
| Push | `notifications` | FCM HTTP v1 (conta de serviço em `ZENY_FCM_CREDENTIALS`; vazia, push desligado) | — | Sim |
| E-mail (opcional) | `notifications` | SMTP (relatórios do fechamento à gerência) | — | Sim |
| Impressão | `printing` | Jobs por SSE para o agente, ou por long-poll (`GET /print-agents/me/jobs?wait=`), que cobre proxy que não aceita SSE | Confirmação do agente (`POST …/jobs/{id}/ack`) | Sim (o agente inicia a conexão) |

Como o servidor não verifica sozinho o resultado de um TEF reportado pelo cliente, a **conciliação** (RF-PAG-05) cobre esse risco.

### 12.1 Pagamentos integrados (M7 E01)

A porta, a configuração e o provedor falso dos pagamentos integrados seguem as regras acima, implementadas no próprio `payments` com a FNRH como referência (H2 do M7: a extração das peças comuns para `shared` é decidida na E06, com três integrações reais). A matriz `docs/payments/provider-port-matrix.md` cruza cada operação da porta com a API Pix do BCB e com a API de um adquirente Smart POS.

- **D6, configuração e credencial por provedor.** Uma linha de `payments.provider_settings` por adaptador integrado registrado, criada no boot (desligada, em homologação, versão 0), com ambiente, `enabled`, `client_id` e `client_secret` cifrados e `ETag`. API: `GET` e `PUT /api/v1/payment-providers/{code}/settings` (`payments.settings.manage`, só do Administrador) e `POST …/settings/clear-credentials`, na forma da limpeza descrita acima. As URLs e os prazos ficam em `zeny.payments.providers.<código>` (`homologation-url`, `production-url`, `connect-timeout` de 5 s, `read-timeout` de 20 s), nunca na configuração gravada, para a credencial nunca ir a um host escolhido pelo usuário; a conexão é relida a cada chamada. Um adaptador pode recusar a produção (`allowsProduction`; o falso recusa). *Alternativa descartada:* a configuração singleton da FNRH, porque pagamentos tem dois provedores ao mesmo tempo (PSP e adquirente, Q-05/Q-13).
- **D8, porta por capacidades.** `PaymentProvider.start` continua (o `MANUAL` não muda); cada adaptador integrado implementa só as capacidades que o fornecedor tem: `PixChargeProvider` (`createCharge`, `charge`), `RefundProvider` (`refund`, `refundStatus`), `TerminalProvider` (`startOperation`, `operation`) e `TransactionSource` (`transactions`), com tipos neutros (`Money`, `Instant` e identificadores validados pelos padrões do BCB ou do servidor). Os adaptadores ficam **sempre** registrados; a escolha por propriedade (`zeny.payments.pix-provider` e `zeny.payments.card-provider`, vazias = capacidade desligada) vale só para as **operações novas**, e a consulta, a devolução e a conciliação de uma intenção vão pelo provedor dela, para trocar de provedor não abandonar as intenções pendentes do anterior (RF-PAG-06). O boot recusa uma escolha com código sem adaptador ou sem a capacidade. A resposta do provedor vira `ProviderObservation` por uma função única (`ProviderObservations.fromCharge`), usada pelo webhook e pela consulta. As falhas seguem a tabela da FNRH (`ProviderFailure`), mais `INTERNAL_ERROR` (outra exceção, temporária); resposta `2xx` ambígua ou incompleta é `UNKNOWN_OUTCOME`, e nada é confirmado. O corpo de uma resposta de erro nunca é interpretado nem registrado: a exceção e a linha de log são texto fixo do servidor, com só a falha, o status HTTP e a operação. Cada chamada HTTP grava uma linha em `payments.integration_call` (*append-only*, sem texto livre, em transação própria) e alimenta `GET /api/v1/payment-providers/{code}/status` (`payments.integration.manage`) e as métricas `zeny_payments_provider_*`, sem `HealthIndicator`. *Alternativa descartada:* uma porta única com `UnsupportedOperationException` nas capacidades que o fornecedor não tem, que só falharia em tempo de execução e deixaria o boot aceitar uma escolha impossível.
- **D9, provedor falso com trava.** O `FAKE_PSP` (`payments/infrastructure/fake/`) é um adaptador de verdade, com `RestClient`, que fala um protocolo mínimo inspirado na API Pix do BCB (`PUT`/`GET /cob/{txid}`, `PUT`/`GET /pix/{e2eid}/devolucao/{id}`, `Authorization: Bearer` montado com o `clientId` e o segredo, sem OAuth). Ele vai na imagem, mas o bean só existe com `zeny.payments.allow-fake-provider=true`: os perfis `local` e `prod` trazem `false`, e só os testes e o ambiente do gate do M7 (E12, contra o WireMock do compose) o ligam; mesmo ligado, ele recusa o ambiente de produção (`422 PAYMENT_PROVIDER_ENVIRONMENT_NOT_ALLOWED`). Por variável de ambiente: `ZENY_PAYMENTS_ALLOWFAKEPROVIDER=true`, `ZENY_PAYMENTS_PIXPROVIDER=FAKE_PSP` e `ZENY_PAYMENTS_PROVIDERS_FAKEPSP_HOMOLOGATIONURL` (o Spring tira o `_` da chave do mapa). Os adaptadores reais (E09, E10) seguem a mesma porta. *Alternativa descartada:* deixar o falso só em `src/test`, porque o gate de ponta a ponta do M7 roda a imagem de produção.

### 12.2 Pedidos de escrita ao provedor de pagamento (M7 E14)

Toda escrita que cria recurso no provedor de pagamento (a cobrança Pix, a devolução e, na E18, o pedido ao terminal) é um **pedido** em `payments.provider_request`, um por recurso (uma cobrança por intenção, uma devolução por linha de devolução), com a referência idempotente gerada pelo servidor (o `txid` da intenção ou a referência da devolução, `[a-z]{32}`) repetida em toda tentativa. Quem cria a intenção ou a devolução enfileira o pedido na mesma transação (`PaymentRequests.enqueueCharge`/`enqueueRefund`) e chama `PaymentRequestSender.send(id)` depois que o método transacional retorna, nunca de uma sincronização `afterCommit`; o job `payments-requests-send` envia o resto. O envio e a consulta recusam transação ativa, e cada operação tem um handler (`ProviderRequestHandler`) que vai pelo provedor da intenção, nunca pela seleção (RF-PAG-06).

- **Tomada com prazo.** Antes da chamada, o pedido é tomado por compare-and-set em transação própria, com um token e um prazo de `connect-timeout + read-timeout` do provedor mais `zeny.payments.requests.claim-margin` (10 s): `tryClaimWrite` grava a marca de escrita em curso (`in_flight`), o ambiente da conexão e o prazo, só num pedido pendente, sem marca e devido; `tryClaimReconciliation` só grava o prazo, num pedido com a marca, sem prazo vigente e devido. Enquanto o prazo vale, nenhuma outra execução (o job, outro envio direto, outra instância) consulta nem cria: a fila (`dueIds`) nem o devolve. Todo resultado é gravado pelo `PaymentRequestRecorder` em transação própria, e só com o token da tomada; quem perdeu a tomada não grava nada nem deixa trilha.
- **A marca só some com prova.** Ela some quando o id remoto é gravado (`SENT`) ou quando algo prova que nada saiu: falha local antes da chamada (`REQUEST_INVALID`, `CAPABILITY_MISSING`), provedor sem configuração (`NOT_CONFIGURED`, que não gasta tentativa) ou `UNAVAILABLE` numa escrita (conexão recusada ou timeout de conexão). Qualquer outra falha a mantém, inclusive no `FAILED`: `SERVER_ERROR`, `UNKNOWN_OUTCOME` e `INTERNAL_ERROR` são temporárias; `VALIDATION`, `UNAUTHORIZED`, `FORBIDDEN` e `NOT_FOUND`, permanentes. A falha local só é gravada sem marca prévia ou depois de a consulta provar que nada existe: um pedido marcado (mesmo com a intenção vencida) concilia antes.
- **Conciliação antes de repetir.** Com a marca e o prazo vencido (resposta perdida, queda entre a chamada e a gravação), a execução seguinte consulta o recurso pela referência. Achado e casado (referência e valor), grava `SENT` sem criar de novo; provado inexistente (o adaptador lança `NOT_FOUND` para o recurso consultado; no adaptador real, só com prova do provedor, nunca um `404` de rota), renova a tomada (`renewForResend`) e reenvia na mesma execução, com a mesma referência; sem prova (outra falha, resposta que não casa), `UNKNOWN_OUTCOME` com a marca, nada criado. `NOT_CONFIGURED` na consulta devolve o prazo sem gastar tentativa e mantém a marca. Com o ambiente da conexão diferente do ambiente da marca, nada é consultado (o recurso está no outro ambiente) e o resultado é `UNKNOWN_OUTCOME`. *Custo aceito:* com o ambiente trocado de vez, o pedido chega a `FAILED` e só sai pelo `dismiss`.
- **Backoff e encerramento.** A falha temporária reagenda com `initial-backoff × 2^(n−1)` até `max-backoff` (1 min a 1 h), e a 8ª tentativa vira `FAILED` com alerta (`notifications.integration-failure`, para quem tem `payments.integration.manage`, depois do commit; o resultado fica gravado mesmo se o alerta falhar). O `retry` (`FAILED → PENDING`, tentativas zeradas) **preserva a marca**: a execução seguinte concilia antes de criar. O `dismiss` só encerra um `FAILED`, nunca um `PENDING`, que poderia ter uma escrita em curso sem conciliação. *Custo aceito:* um `PENDING` de provedor desligado de vez não pode ser encerrado; ele fica visível no status (`requests` em `GET /api/v1/payment-providers/{code}/status`) e na métrica `zeny_payments_provider_requests`, e o envio só pede os pedidos dos provedores com conexão, para eles não ocuparem o lote dos demais.
- **Contrato do adaptador e resíduo aceito.** A garantia "nenhuma outra execução repete uma escrita no ar" só vale se a **chamada inteira da porta** (inclusive a autenticação, como o token OAuth da E09, retries internos e redirecionamentos) termina antes de `connect-timeout + read-timeout` contados da tomada, e se as leituras locais entre a tomada e o HTTP (a conexão, a credencial, a intenção) cabem na `claim-margin`. Isso é contrato de todo adaptador de escrita (KDoc de `ProviderCapability`); um adaptador que não o cumpre exige um prazo de tomada maior. Cumprido o contrato, o único resíduo é uma pausa longa da JVM (GC, suspensão da máquina) entre a tomada e a chamada que passe do prazo: outra execução então concilia e, se a consulta não achar o recurso, reenvia enquanto a primeira chamada ainda sai. As duas usam a mesma referência idempotente, e o provedor não cria um segundo recurso com ela (a confirmar no adaptador real, E09). A gravação tardia da primeira execução não se aplica (token antigo).
- **Observabilidade.** Além do status, a métrica `zeny_payments_provider_requests{provider,status}` tem uma série por situação (`pending`, `sent`, `failed`, `dismissed`) e a série `in_flight`, que **não é situação**: ela conta de novo os `pending` e `failed` com a marca. Um `sum by (provider)` sobre todas as séries conta esses pedidos em dobro; o total é a soma das quatro situações (decisão da E14: o nome fica e a sobreposição é documentada). No envio em lote, uma leitura de conexão que falha num provedor conta como "sem conexão" só para ele naquela execução (log com o código e a classe da exceção), e os pedidos dos outros saem.
- **Log e trilha.** O motivo gravado é sempre um código estável (o nome do `ProviderFailure` ou o código local), nunca texto do provedor; o log leva id do pedido, operação, provedor e falha, nunca credencial, corpo ou dado pessoal; a trilha (`payments.request.send`, ator sistema) só a situação, as tentativas, a marca e o código.
- **Na API** (M7 E02): `GET /api/v1/payment-provider-requests` (cursor por id, filtro `status`), `POST …/{id}/retry` e `POST …/{id}/dismiss`, todos com `payments.integration.manage` (`403` sem ela, sem efeito nem trilha), como as submissões da FNRH; `404 PAYMENT_REQUEST_NOT_FOUND` e `409 PAYMENT_REQUEST_INVALID_TRANSITION`; a resposta mostra a operação, o provedor, a intenção, a situação, as tentativas, a marca e o código da última falha, nunca a referência idempotente nem o id remoto.

#### Cobrança Pix: confirmação, polling e expiração (M7 E02)

A cobrança Pix (`PaymentsApi.startPixCharge` e `sendPixCharge`) cria a intenção pendente pelo domínio, com o `txid` gerado pelo servidor e a validade de 1 minuto a 7 dias, a cadência de verificação (`payments.pix_charge_check`) e o pedido `CREATE_PIX_CHARGE`; o copia-e-cola fica em `payments.pix_charge` (*append-only*), gravado com o `SENT`. A confirmação tem um caminho só, `PixChargeChecks.check(intentId)`, fora de transação: consulta `pixCharges(provedor da intenção).charge(txid)`, converte por `ProviderObservations.fromCharge` e aplica por `PaymentConfirmations.confirm` ou vence pelo `PaymentIntentService.expire`. O webhook (§12) e o job só a disparam. O resultado (`PixCheckOutcome`) é `Confirmed`, `AlreadyConfirmed`, `Failed` (a cobrança removida no provedor: a intenção passa a `FAILED`), `Expired`, `StillPending`, `Discrepancy`, `QueryFailed` ou `NotApplicable`.

- **Confirmação endurecida.** Idempotente pelo `endToEndId` sob a trava da intenção: webhook e job ao mesmo tempo geram um `PaymentSucceeded`. O instante da confirmação é o do pagamento no provedor limitado a `[criação da intenção, agora]`. O mesmo `endToEndId` já usado por outra intenção vira a divergência `DUPLICATE_END_TO_END_ID`, sem confirmar, e o índice único parcial `payment_intent_end_to_end_id_uk` é a rede contra a corrida entre duas intenções (a segunda falha, e a verificação seguinte grava a divergência). Pagamento visto numa intenção já `EXPIRED` vira `PAID_AFTER_EXPIRY`; pago enquanto ainda `PENDING`, mesmo notado depois da validade, confirma. A mesma observação vista de novo (dois avisos, o aviso e o job, o job a cada rodada) não grava outra divergência nem trilha: uma por intenção, tipo e `endToEndId`, lida sob a trava da intenção, com o índice único `confirmation_discrepancy_observation_uk` como rede (não parcial: o `endToEndId` observado é obrigatório em todo tipo).
- **Intenção segurada por divergência.** Uma intenção `PENDING` com `AMOUNT_MISMATCH` ou `DUPLICATE_END_TO_END_ID` gravada (o dinheiro chegou, mas não a confirma) sai da verificação automática: o job não a seleciona, o webhook não a marca, a verificação não a consulta e ela não vence. Fica para a conciliação (E05). *Custo aceito:* ela fica `PENDING` até alguém conciliar; a alternativa (consultar e gravar a cada rodada) enchia a tabela *append-only* e a trilha para sempre.
- **Cadência.** Cada cobrança tem `next_check_at`, `checks` e `requested_at` (o aviso do webhook ainda não atendido). Depois de cada consulta, `checks + 1`, a próxima em `max(30 s, min(idade/10, 30 min))`, e o aviso só é limpo se a consulta respondeu e ele é de até o início da verificação (`requested_at <= startedAt`): um aviso que chegou durante a consulta continua pendente. A falha da consulta vai ao log só com a falha estável; a cadência anda e o aviso fica. Uma pendente ainda não enviada e não vencida não é consultada, mas a cadência anda (o aviso, se houver, fica para quando ela sair), para não voltar a cada rodada.
- **Polling.** O job `payments-pix-checks` (§13) escolhe as devidas por `next_check_at`, as mais atrasadas primeiro, até `zeny.payments.pix.checks.batch-size` (50): com `zeny.payments.pix.polling-enabled` (padrão `true`, o modo de produção sem webhook, RNF-02), todas as pendentes; com `false`, só as avisadas e as vencidas; e as `EXPIRED` com aviso pendente (aviso tardio). Cada cobrança é isolada: uma exceção vai ao log só com as classes (`ExceptionClasses.chain`) e adia a dela pelo prazo máximo, sem tomar a vez das outras; uma linha de cadência sem o pedido da cobrança também é adiada pelo prazo máximo, com log só do id.
- **Expiração só com prova** (`ExpiryProof`, ação `payments.payment-intent.expire`, ator sistema, condicionada a ainda pendente e com a validade passada):
  - pedido `SENT`: a consulta diz que a cobrança segue ativa e a validade passou há mais de `zeny.payments.pix.expiry-grace` (`PT2M`; o relógio do provedor não bate ao segundo com o nosso);
  - pedido marcado (escrita em curso ou incerta) e nunca `SENT`: só depois da validade mais a margem e com a marca no ambiente atual do provedor, consulta pelo `txid`; o `404` do recurso prova que a cobrança não existe e vence, mas só sem tomada vigente do pedido e com o ambiente da marca igual ao da conexão vigente, os dois conferidos sob a trava dele; ativa vence como acima; paga confirma; outra falha espera. Com a marca de outro ambiente (o administrador trocou de ambiente depois da escrita), nada é consultado nem vence, como no envio (acima): a consulta sairia no ambiente vigente, onde o recurso não está, e a cobrança espera até o ambiente voltar ou alguém encerrar o pedido;
  - pedido sem marca e nunca `SENT` (provedor sem conexão, `FAILED` local, `DISMISSED`): vence sem consultar, numa transação que trava antes a linha do pedido e confere que ele continua sem marca (a ordem do envio, que grava o pedido e depois toca a intenção); o envio que o tomar depois cai no `REQUEST_INVALID`, porque a intenção já não está pendente, e o handler nunca cria cobrança com a validade passada.
- **Aviso tardio.** O aviso de uma cobrança `EXPIRED` há no máximo `zeny.payments.pix.late-notice-window` (`P1D`) e sem `PAID_AFTER_EXPIRY` dispara a consulta: paga vira a divergência; ainda ativa no provedor só limpa o aviso, sem divergência. Fora da janela, ou com a divergência já gravada, o aviso é limpo sem consultar (inclusive pelo job, que nunca o deixa marcado para sempre).
- **Webhook Pix.** `POST /api/v1/payments/webhooks/{code}/pix` com `{"pix":[{"txid":…}]}`: até 50 itens e 16 KiB (`413`), `txid` opcional de 1 a 35 letras ou dígitos (a API Pix do BCB o tem opcional no Pix recebido); o item sem `txid`, ou com `txid` fora do padrão de cobrança (26 a 35), é ignorado, e o lote responde `204` (decisão da E02, delegada pelo usuário: um item malformado não faz o PSP desativar o webhook; o polling cobre). Lixo (não alfanumérico, mais de 35, mais de 50 itens, JSON ilegível) é `400`. As verificações vão ao executor `paymentsPixChecksExecutor` (2 threads, fila de 50, sem o contexto de segurança da requisição: ator sistema), que serve também o webhook do terminal ("Webhook do terminal e terminais Smart POS (M7 E22)"), uma por intenção de cada vez: o aviso repetido enquanto a verificação dela ainda está na fila ou no ar não enfileira outra. Item nulo na lista (`{"pix":[null]}`) é `400`.

#### Devolução Pix: pedido, verificação e divergências (M7 E16)

A devolução de um **Pix recebido** (pelo `endToEndId`; o estorno de cartão é outro contrato, E03/E04) é pedida e lida pela `PaymentsApi` (`requestRefund`, `sendRefund`, `refund`), sem conferir permissão (o `billing` confere na E17), e vai sempre pelo provedor da intenção (RF-PAG-06).

- **Pedir e enviar (D1).** `request` grava, numa só transação de quem chama, a devolução, a linha de cadência (`payments.refund_check`, primeira verificação 30 s depois) e o pedido `REFUND` ao provedor; recusa antes de gravar, nesta ordem, `PAYMENT_REFUND_NOT_SUPPORTED` (provedor sem devolução, ou intenção sem `endToEndId`), `PAYMENT_REFUND_INTENT_NOT_CONFIRMED`, `PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED` e `PAYMENT_REFUND_EXCEEDS_CONFIRMED`. `send` roda fora de transação e chama o `PaymentRequestSender`; a falha do provedor não é exceção: a devolução segue `REQUESTED` com o pedido `PENDING`.
- **Eventos (D2).** `PaymentRefunded` (com `refundedAt`) e `PaymentRefundFailed` (com `failedAt` e o código), um por transição, no outbox.
- **Aplicar a observação (D3).** `PaymentRefunds.apply` é idempotente: `Refunded` numa devolução pedida a confirma; `NotDone` a recusa (`PROVIDER_NOT_DONE`) e devolve o valor ao disponível; a mesma observação de novo é `Unchanged`, sem evento. A observação contrária ao estado final (`REFUNDED_AFTER_FAILURE`, `NOT_DONE_AFTER_SUCCESS`) não muda a devolução: grava uma divergência em `payments.confirmation_discrepancy` (com `refund_id`, uma por devolução e tipo) para a conciliação (E05).
- **Verificação pela consulta (D4, D5).** O job `payments-refund-checks` (§13) escolhe as devoluções `REQUESTED` devidas por `next_check_at`, as mais atrasadas primeiro, até `zeny.payments.refunds.checks.batch-size` (50), e `RefundChecks.check` (fora de transação) consulta `refundStatus` pelo provedor da intenção e aplica. Só aceita resposta com o nosso id e o valor da devolução; senão é falha da consulta, nada aplicado e nada do corpo no log. A cadência é a da cobrança (`checks + 1`, próxima em `max(30 s, min(idade / 10, 30 min))`); uma exceção numa devolução vai ao log só com as classes e adia a dela por 30 min.
- **Pelo pedido ao provedor.** `SENT`: consulta. `FAILED` (à espera de `retry` ou `dismiss`) e `PENDING` com a marca ou com o provedor com conexão: nada a consultar. `PENDING` sem marca de escrita em curso, provedor sem conexão e devolução pedida há mais de `zeny.payments.refunds.unsent-timeout` (`PT24H`): recusa com `REQUEST_NOT_SENT`, sem consulta. `DISMISSED` sem marca: recusa com `REQUEST_DISMISSED`, sem consulta; com marca no ambiente da conexão vigente: consulta, e o `404` do recurso recusa, achada aplica, outra falha espera; com a marca de outro ambiente, nada é consultado nem recusado.
- **Devolução nunca enviada (prova).** As recusas passam por `PaymentRefunds.failUnsent(refundId, code, proof)`, com a prova explícita no molde do `ExpiryProof` (`UnsentProof.NoMark`, ou `NotFound` com o ambiente em que a consulta saiu): trava a linha do pedido, intenção e devolução, nessa ordem, e confere a prova sob a trava; sem ela, nada muda. O envio que tomar o pedido depois cai no `REQUEST_INVALID` do `RefundRequestHandler`, porque a devolução já não está `REQUESTED`, sem `PUT`; a concorrência dos dois nunca dá o `PUT` e a recusa juntos. A prova do `404` exige também, sob a trava do pedido, a conexão vigente no ambiente da marca (como a expiração da cobrança), porque a consulta relê a conexão ao sair. Uma entrada de trilha por recusa (`payments.refund.fail-unsent`).
- **Custos aceitos.** A devolução com pedido `FAILED` fica `REQUESTED`, segurando o valor, até `retry` ou `dismiss`; a com pedido `DISMISSED` e marca de outro ambiente só sai se o ambiente voltar; a recusa `REQUEST_DISMISSED` espera a cadência (até 30 min); a devolução com pedido `PENDING` com a marca de escrita em curso e o provedor sem conexão fica `REQUESTED`, com o valor retido, até a conexão voltar ou o pedido ser encerrado, porque só a consulta prova que nada saiu; a `REQUEST_NOT_SENT` espera o `unsent-timeout`, e um desligamento temporário do provedor mais longo que ele também recusa a devolução, que o operador pede de novo (o prazo é configurável); depois dela o pedido segue `PENDING` e, quando a conexão volta, o envio o toma, cai em `REQUEST_INVALID` e termina `FAILED` com alerta para uma devolução já encerrada (o mesmo resíduo da cobrança vencida nunca enviada da E02; nota para a E12). *Descartado para o provedor desligado depois do pedido:* aceitar a saída "religar o provedor" (prende o valor); aceitar `dismiss` de `PENDING` (a E14 o recusa de propósito, porque um `PENDING` pode ter escrita em curso).

#### Recebimento integrado na conta (M7 E15)

O recebimento por Pix numa conta do `billing` (pagamento comum ou sinal) é um **pedido de recebimento**, `billing.receipt_request` (domínio `ReceiptRequest`), uma linha de fluxo mutável como o turno de caixa: nunca apagada, com a situação como única parte que muda (RN-03: `billing.payment` continua só inserido e só existe confirmado).

- **Pedido neutro quanto à forma (D1).** Colunas: conta, forma (`method`, hoje `PIX`), `payment_intent_id` (único e opaco, sem chave entre schemas), valor, sinal, turno, operador e instante de quem pediu, situação, `confirmed_at` (o `succeededAt` do evento), `payment_id` (só em `RECORDED`) e a versão; `CHECK`s amarram a situação às colunas. Situações e transições: `AWAITING_PAYMENT → RECORDED | UNALLOCATED` e `UNALLOCATED → RECORDED`. Só os dados que o `billing` conhece ficam na tabela; `txid`, copia-e-cola, vencimento e a cobrança segurada (`held`) vêm da `PaymentsApi.pixCharge`. A cobrança vencida ou recusada não muda o pedido (não há evento de vencimento): a leitura mostra a situação da intenção. *Alternativas descartadas:* um pedido específico do Pix (`pix_receipt`, `/pix-receipts`, `PIX_RECEIPT_UNALLOCATED`), que obrigaria o Smart POS da E03 a duplicar tabela, regra e pendência ou a renomear contrato publicado; guardar o pedido no `payments`, que não conhece conta nem turno (§3.1); criar o `Payment` já no `POST`, contra a RN-03. O Smart POS acrescenta a forma ao `CHECK` e o próprio subobjeto da resposta, sem tabela, view, pendência nem rota novas.
- **Pedir a cobrança (D2).** Duas operações públicas, chamadas pelo controller (nunca uma chamada interna do mesmo bean, que não passaria pelo proxy): `ReceiptRequestService.request` (`@Transactional`, `@Audited`) exige `billing.payments.receive`, o turno aberto do usuário (`422 CASHIER_SHIFT_REQUIRED`) e a conta aberta (`409 FOLIO_CLOSED`), chama `PaymentsApi.startPixCharge` e grava o pedido; depois que ela retorna, `ReceiptRequestCharges.send` (bean sem transação) chama `sendPixCharge` e relê o pedido. Qualquer exceção do envio é capturada e vai ao log só com a classe: a resposta sai `201` sem copia-e-cola e o job da E14 envia depois, para nenhum `500` ficar guardado pela `Idempotency-Key` e nenhum `409` liberar a chave depois de a cobrança existir. O copia-e-cola só sai na resposta HTTP com a intenção `PENDING` e não segurada por divergência; nunca em log, trilha, exceção nem `toString`.
- **Regra do turno (H4) e "a alocar" (D4).** O `PaymentSucceededListener` (assíncrono, em transação própria, ator sistema, idempotente pela intenção) chama `ReceiptRequestService.confirm`: confere que o valor do evento é o do pedido, escolhe o turno com a linha travada (o `requested_shift_id` se ainda aberto, senão o turno aberto de quem pediu) e registra o `Payment` em nome de quem pediu, por `INSERT … ON CONFLICT (payment_intent_id) WHERE payment_intent_id IS NOT NULL DO NOTHING`; sem turno aberto, ou com a conta encerrada, o pedido vira `UNALLOCATED` com `confirmed_at`. O turno fechado nunca muda (`cashier_shift_id` segue `NOT NULL`). O `billing` só tira um pedido de `AWAITING_PAYMENT` por `PaymentSucceeded`: o `payments` não chama o `billing` (§3.1).
- **Ordem das travas.** A mesma em todo caminho: pedido de recebimento → turno → conta → data operacional (`BillingOperations.stamp()` chama `HotelApi.lockBusinessDate()`, a trava `FOR SHARE` de RF-FEC-05). Por isso a confirmação concorrente ao fechamento do turno entra no turno antes do fechamento ou fica "a alocar", e a concorrente ao avanço da data operacional carimba a data vigente no commit: o avanço espera o registro em curso (que fica na data velha), e o registro que chega à data depois do avanço carimba a nova, nunca uma data já fechada.
- **Alocação manual e a conta (D5, D6).** `POST …/receipt-requests/{id}/allocate` (`billing.payments.receive`, `Idempotency-Key`) registra o `Payment` no turno aberto e em nome de quem aloca, com a data operacional corrente, pelo mesmo `addIfAbsent`; a conta encerrada pede a reabertura (`409 FOLIO_CLOSED`) e o pedido fora de `UNALLOCATED` é `409 RECEIPT_REQUEST_NOT_UNALLOCATED`. O recebimento "a alocar" aparece na lista `GET …/receipt-requests?status=UNALLOCATED` da conta, não no saldo: o `FolioResponse` não muda, porque o saldo só conta pagamento registrado e um total "a alocar" esconderia que o dinheiro ainda não está em turno nenhum.
- **Pendência do fechamento (D7).** A view `billing.report_receipt_requests` tem uma linha por pedido, em qualquer situação e sem filtro, com as colunas documentadas na migração e os privilégios das demais views `report_*` (só `SELECT`). O `reporting` a lê (`ReportingQueries.unallocatedReceiptRequests()` filtra `UNALLOCATED` e pega o número da conta em `report_folios`): `GET /api/v1/reports/end-of-day-pending` ganha `receiptRequests` (aditivo), `ReportingApi.endOfDayPendingItems()` ganha o tipo `RECEIPT_UNALLOCATED` (referência: o id do pedido; `detail`: `"recebimento <forma> a alocar da conta <número>"`, sem valor nem nome, RN-13), e a exportação e o PDF do dia a listam. A etapa `end-of-day-pending` do fechamento não muda: usa o nome do tipo e registra a pendência como `EndOfDayIssue`. `AWAITING_PAYMENT` e `RECORDED` nunca são pendência.
- **Riscos residuais aceitos.** (a) A repetição do `POST` com a mesma `Idempotency-Key` devolve a resposta guardada, inclusive o copia-e-cola, mesmo que a cobrança já esteja paga ou segurada; a resposta guardada é cifrada em repouso, e quem repete normalmente não recebeu a primeira resposta. (b) Na alocação, a anomalia "já existe pagamento da intenção sem pedido `RECORDED`" falha com `500`, que a `Idempotency-Key` guarda; os caminhos públicos não a alcançam, por causa da trava do pedido.

#### Reembolso integrado na conta (M7 E17)

O reembolso de um recebimento que entrou pelo provedor (hoje o Pix) é um **pedido de reembolso**, `billing.refund_request` (domínio `RefundRequest`), uma linha de fluxo mutável como o pedido de recebimento: nunca apagada, com a situação como única parte que muda (RN-03: `billing.payment` continua só inserido, e a linha de reembolso só nasce da devolução confirmada, pelo `PaymentRefunded`). O recebimento `MANUAL` segue o reembolso manual de hoje.

- **Pedido (D1).** Colunas: conta, recebimento original (chave composta com a conta), forma e sinal copiados do original (o `check_payment_refund` exige que a linha de reembolso os repita), valor, motivo (texto livre normalizado: vai à linha de reembolso, nunca à trilha, à view `report_*`, ao log nem à resposta), `refund_id` (a devolução do `payments`, única e opaca, sem chave entre schemas), turno, operador e instante de quem pediu, aprovação de superior (id e aprovador, ambos ou nenhum), situação, `settled_at` (o `refundedAt` ou o `failedAt` do evento), `failure_code`, `refund_payment_id` (só em `RECORDED`) e a versão; `CHECK`s e um gatilho de transição amarram a situação às colunas, e outro gatilho recusa `DELETE`. Situações: `AWAITING_REFUND → RECORDED | UNALLOCATED | FAILED` e `UNALLOCATED → RECORDED`. Nenhum dado do provedor fica na tabela.
- **Pedir e enviar (D2, D3).** `RefundRequestService.request` (`@Transactional`, `@Audited`) confere, nesta ordem: `billing.folios.read`, valor e motivo, o turno aberto de quem pede (`422 CASHIER_SHIFT_REQUIRED`), a conta aberta (`409 FOLIO_CLOSED`), o recebimento da conta, a intenção (provedor `MANUAL` é `422 REFUND_REQUEST_NOT_INTEGRATED`), o reembolsável (`billing.domain.PaymentRefunds` com os pedidos `AWAITING_REFUND` e `UNALLOCATED` somados ao já reembolsado: `422 PAYMENT_NOT_REFUNDABLE` e `422 REFUND_EXCEEDS_REFUNDABLE`) e a aprovação de superior pelo mesmo `SensitiveAction` do reembolso manual (RN-12: ação sensível `billing.payment.refund` com a permissão `billing.payments.refund`, limite `maxAmount` sobre o cumulativo com os pedidos em andamento, step-up por aprovação, `403 APPROVAL_REQUIRED`); só então chama `PaymentsApi.requestRefund` (as recusas dela, como `422 PAYMENT_REFUND_PROVIDER_NOT_CONFIGURED`, sobem sem gravar nada, e o consumo do token de aprovação volta com a transação) e grava o pedido. Nenhuma linha em `billing.payment`. Depois que a transação retorna, `RefundRequestSending.send` (bean sem transação, nunca um `afterCommit`) chama `PaymentsApi.sendRefund` e relê o pedido; nenhuma exceção escapa (log só com as classes), para nenhum `500` ficar guardado pela `Idempotency-Key` e a chave não ser liberada depois de a devolução existir. A trilha tem três entradas por pedido, uma do `billing` (`billing.refund-request.request`, sem o motivo) e duas aninhadas do `payments`: custo aceito, cada uma é da sua entidade.
- **HTTP (D4).** `POST /folios/{folioId}/refund-requests` (corpo `paymentId`, `amount` e `reason`, todos obrigatórios; `Idempotency-Key`; cabeçalho de aprovação como o `/refund`; `201`), `GET /folios/{folioId}/refund-requests?status=&cursor=&limit=` e `GET …/{refundRequestId}` (`billing.folios.read`; outra conta é `404 REFUND_REQUEST_NOT_FOUND`) e `POST …/{refundRequestId}/allocate`. O `paymentId` vem no corpo; o inexistente **ou de outra conta** responde `400 UNKNOWN_PAYMENT` e não o `422` da regra "Erros" da §7, para não revelar recebimento de outra conta (alternativa `422` descartada). A resposta traz a situação do provedor (`refundStatus` e `sending`, lidos da `PaymentsApi.refund`, enums extensíveis) sem texto do provedor e sem o motivo; a lista lê a `PaymentsApi.refund` linha a linha, o mesmo N+1 do recebimento (E05). O `refundable` do `PaymentView` passa a descontar os pedidos em andamento (mudança de sentido, descrita no contrato); `refunded` continua só as linhas registradas.
- **Resultado e regra do turno (H4, D5).** `RefundRequestListeners` (`@ApplicationModuleListener`, ignora o que não é `billing.folio`) chama `confirm` (`PaymentRefunded`) e `fail` (`PaymentRefundFailed`), casando pelo `refundId`. `confirm` trava o pedido, escolhe o turno com a linha travada (o guardado se ainda aberto, senão o aberto de quem pediu), trava a conta e registra a linha `REFUND` em nome de quem pediu (forma, sinal, motivo e aprovação do pedido; reembolsável calculado sem o próprio pedido); sem turno aberto, ou com a conta encerrada, o pedido vira `UNALLOCATED`. Turno fechado nunca muda. Evento repetido não cria segunda linha (a situação do pedido é a trava); pedido ausente ou valor diferente falha e fica visível no outbox; `fail` leva `AWAITING_REFUND` a `FAILED` com o código estável e o valor volta ao reembolsável.
- **Ordem das travas.** A mesma em todo caminho: pedido de reembolso → turno → conta → data operacional (`BillingOperations.stamp()` chama `HotelApi.lockBusinessDate()`, `FOR SHARE`, RF-FEC-05); no pedir, que ainda não tem pedido: turno, conta, a intenção e a devolução no `payments`. A confirmação concorrente ao avanço da data carimba a data vigente no commit, nunca uma data já fechada (provado com as duas ordens forçadas).
- **Alocação (D6).** `POST …/{id}/allocate` (`billing.payments.refund`, `Idempotency-Key`, sem novo step-up: a aprovação é a do pedido) registra a linha no turno aberto e em nome de quem aloca, com a data corrente; só `UNALLOCATED` (`409 REFUND_REQUEST_NOT_UNALLOCATED`), conta aberta (`409 FOLIO_CLOSED`) e turno aberto (`422 CASHIER_SHIFT_REQUIRED`). *Descartada:* `billing.payments.receive`, que daria a quem só recebe o poder de lançar uma saída de dinheiro.
- **Pendência do fechamento (D7).** A view `billing.report_refund_requests` tem uma linha por pedido, em qualquer situação e sem filtro, com todas as colunas do pedido menos `reason` e `version` e só `SELECT` para o papel da aplicação. O `reporting` a lê (`ReportingQueries.unallocatedRefundRequests()` filtra `UNALLOCATED` e pega o número da conta em `report_folios`): `GET /api/v1/reports/end-of-day-pending` ganha `refundRequests` (aditivo), `ReportingApi.endOfDayPendingItems()` ganha `REFUND_UNALLOCATED` (referência: o id do pedido; `detail`: `"reembolso <forma> a alocar da conta <número>"`, sem valor nem nome, RN-13), e a exportação CSV e XLSX (aba "Reembolsos a alocar") e o PDF do dia a listam. A etapa `end-of-day-pending` do fechamento não muda, e a aresta `endofday → reporting` também não. `AWAITING_REFUND`, `RECORDED` e `FAILED` nunca são pendência.
- **Alternativas descartadas.** Um único `POST …/refund` com `201` (manual) ou `202` (integrado), resposta polimórfica ruim para o SDK gerado; `POST …/payments/{p}/refund-requests`, que dividiria o recurso em duas bases; reembolsar direto o recebimento ainda "a alocar" (E15), que criaria um reembolso sem recebimento na conta (o `check_payment_refund` exige o original): o operador aloca o recebimento antes e depois reembolsa.
- **Custos aceitos.** (a) O reembolso cujo pedido ao provedor ficou `FAILED` segue `AWAITING_REFUND`, segurando o valor, até `retry` ou `dismiss` no `payments` (E05 acompanha). (b) O recebimento "a alocar" precisa ser alocado antes de reembolsado. (c) O `refundable` publicado passa a descontar os pedidos em andamento. (d) O `POST …/payments/{paymentId}/refund` (manual) seguia aceito em recebimento integrado; a E03 o decidiu (H14 c, "Cartão TEF (M7 E03)" abaixo): só passa quando o `payments` prova que não devolve e sem pedido em andamento, o que torna inalcançável o limite cumulativo do manual contando os pedidos em andamento (o manual só passa sem pedido em andamento). (e) A trilha tripla do pedido (uma do `billing`, duas do `payments`). (f) O `paymentId` de outra conta responde `400 UNKNOWN_PAYMENT`, não `422`.

#### Cartão TEF (M7 E03)

O cartão no terminal TEF do hotel é um recebimento **reportado pelo cliente**: o servidor não fala com o terminal, não recebe número de cartão (RNF-10) e guarda só terminal, adquirente, NSU, autorização, bandeira e 4 últimos dígitos. O pedido de recebimento da E15 passa a aceitar `CREDIT_CARD` e `DEBIT_CARD` (o `CHECK` de `method` foi alargado; nenhuma coluna nova) com `card: {mode: TEF}`.

- **`payments` (D2, D3).** Provedor `TEF`, próprio e não integrado (sem credencial nem pedido ao provedor), ligado por `zeny.payments.tef.enabled`. `PaymentsApi.startCardIntent` cria a intenção `PENDING` com validade de 1 a 60 minutos; `reportCardResult` grava a transação em `payments.card_transaction` (*append-only*, idempotente por terminal e NSU normalizados) e devolve `RECORDED`, `DISCREPANCY` ou `DECLINED`; o aprovado numa intenção pendente confirma a intenção (`PaymentSucceeded` pelo outbox, `providerReference` nulo), a recusa a falha com `TEF_DECLINED`, e o aprovado numa intenção já final grava a divergência `CARD_APPROVED_AFTER_FINAL`, sem pagamento. O job `payments-tef-expiry` (§13) vence sem consulta a intenção passada da validade.
- **`billing` (D4).** `POST /folios/{folioId}/receipt-requests` cria a intenção TEF e **não** envia cobrança Pix. `POST …/receipt-requests/{id}/card-result` (`billing.payments.receive`, `Idempotency-Key`; corpo `terminalId`, `acquirer?`, `nsu?`, `authorizationCode?`, `brand?`, `last4?`, `amount`, `approved`, `declineCode?`, todo texto com `@NoCardNumber`) chama `reportCardResult` e devolve o `outcome`. Ele não depende da conta nem do turno (a regra H4 leva a "a alocar"), e só o pedido de cartão TEF o aceita (`409 RECEIPT_REQUEST_NOT_CARD` fora do cartão; `409 RECEIPT_REQUEST_NOT_TEF` no pedido Smart POS, sem chamar o `payments`, E22); a situação do pedido não é conferida: o `payments` decide o replay (o mesmo `outcome`, mesmo com o pedido já registrado), a `DISCREPANCY` (NSU novo aprovado numa intenção já final) ou o `409 CARD_REPORT_CONFLICT`. O `PaymentSucceededListener` registra o pagamento pela regra H4 com as referências da transação `RECORDED` (`ReceiptRequest.draft(references)`). O pedido e o pagamento mostram `card: {mode, terminalId, acquirer, verification}` com `verification = UNVERIFIED` (reportado pelo cliente e ainda não conciliado; nulo no pedido antes de haver venda gravada). Desde a E22, o `card` traz também `chargeStatus` (a situação da intenção, também no TEF) e, só no pedido do Smart POS, `requestStatus` e `held`: ver "Smart POS na conta (M7 E22)" abaixo.
- **Dígitos no terminal e no adquirente (RNF-10).** Como o NSU e a autorização (M3), `terminalId` e `acquirer` aceitam no máximo 12 dígitos **no total**, com qualquer separador (`_`, `-`): mais que isso é `400 CARD_NUMBER_NOT_ACCEPTED` no campo, sem eco, no domínio (`CardReport`) e no `CHECK` de `payments.card_transaction`; assim um PAN, com o CVV colado ou em grupos, nunca chega à tabela *append-only*.
- **Contrato de duas fases (H14 a), por `code`, exaustivo** (escrito no OpenAPI): o cliente só confirma a venda no terminal depois da resposta. `200 RECORDED`: confirmar no terminal. `200 DISCREPANCY`: desfazer se ainda puder (a divergência fica para a conciliação). `200 DECLINED`: nada a confirmar. `422 CARD_AMOUNT_MISMATCH`, `400 VALIDATION_FAILED`, `400 PAYMENT_INTENT_INVALID`, `400 CARD_NUMBER_NOT_ACCEPTED`: nada foi gravado, desfazer. `409 CARD_REPORT_CONFLICT`: **não desfazer** (o par terminal + NSU já está gravado), repetir o reporte original ou escalar. `409 CONCURRENT_UPDATE`: repetir o mesmo reporte (a mesma chave serve). `5xx` e timeout: repetir o mesmo reporte com uma `Idempotency-Key` nova (o `5xx` fica guardado sob a chave; o NSU e o terminal tornam a repetição segura). `403`: não confirmar; pedir a um operador com `billing.payments.receive` que repita o mesmo reporte, ou escalar (a venda pode já estar gravada: a repetição de um operador sem permissão, ou depois de revogada, também dá `403`). `404`: desfazer (determinístico: o pedido não é desta conta). `409 RECEIPT_REQUEST_NOT_CARD` e `409 RECEIPT_REQUEST_NOT_TEF` (pedido Smart POS, E22): não confirmar e escalar. Código ou `outcome` desconhecido: não confirmar, repetir ou escalar.
- **Reembolso manual de recebimento integrado (D5, H14 c).** `PaymentService.refund` de um recebimento cuja intenção não é `MANUAL` só passa se o `payments` provar que não devolve por ela (`PaymentsApi.refundSupport`: `NOT_SUPPORTED`, como o cartão TEF até a E19, ou `PROVIDER_NOT_CONFIGURED`, o provedor desligado) e sem pedido de reembolso integrado em andamento; senão `422 REFUND_REQUIRES_PROVIDER`, apontando para `/refund-requests`. A conferência vem depois de achar o recebimento e **antes do reembolsável**, do limite e da aprovação.
- **Alternativas descartadas (H14).** Aceitar sempre o aprovado, mesmo depois da validade (esconderia a divergência); recusar o aprovado tardio e deixar à E05 (o dinheiro já saiu do cliente); o código do adquirente no `mode` (a H14 b o quer na transação).
- **Custos aceitos.** (a) O aprovado que chega entre `expiresAt` e a próxima rodada do job (`PT1M`) ainda encontra a intenção `PENDING` e fica `RECORDED`: o pagamento vale, a validade é do job e não do relógio do reporte. (b) Qualquer operador com `billing.payments.receive` reporta, não só quem pediu (a trilha registra quem reportou). (c) O pedido `AWAITING_PAYMENT` cuja intenção foi recusada ou venceu fica assim até a E05 conciliar. (c2) O aprovado contraditório a uma recusa já gravada do mesmo terminal e NSU é `409 CARD_REPORT_CONFLICT`, sem pagamento nem divergência: escalar; a E05 casa pela fonte do adquirente. (d) O limite cumulativo do `/refund` manual contando os pedidos em andamento deixa de ser alcançável: o manual só passa em recebimento integrado sem pedido em andamento. (e) O modo do pedido ainda sem venda é sempre `TEF` (deixou de valer na E22: o pedido Smart POS mostra `SMART_POS` e o apelido já antes da venda, pela operação de terminal).

#### Cartão Smart POS (M7 E18)

O cartão no terminal Smart POS é uma venda **pedida pelo servidor** ao terminal, pela API em nuvem do adquirente, atrás da porta `TerminalProvider` (o `FAKE_PSP` a implementa, testado por WireMock; o adquirente real é a Q-13, conferido na E10), e **confirmada só pela consulta** ao provedor. O servidor do cartão fica no `payments`; o webhook do terminal, a lista dos terminais e o recebimento na conta (`billing`) vieram na E22 (H17; "Smart POS na conta (M7 E22)" abaixo).

- **Terminais por apelido (D1).** `zeny.payments.smart-pos.terminals` mapeia o apelido (`^[A-Z0-9_-]{1,32}$`, no máximo 12 dígitos, o que vai a `card_transaction.terminal_id`) para o id do terminal no adquirente (`^[A-Za-z0-9_-]{1,64}$`), validado no boot. O id remoto é resolvido **na criação da intenção** e gravado em `payments.terminal_operation.terminal_ref`: o envio manda esse e a verificação confere esse, mesmo com a configuração repontada depois. *Alternativa descartada:* o cliente mandar o id remoto (alargaria a coluna e afrouxaria a regra dos 12 dígitos da tabela *append-only*).
- **Intenção e pedido (D2, D4).** `startCardIntent` com `mode = SMART_POS` e o apelido cria, na transação de quem chama (`TerminalOperations.start` recusa rodar fora de uma), a intenção `PENDING` do provedor de `zeny.payments.card-provider` (com conexão, senão `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED`; apelido desconhecido, `400 CARD_TERMINAL_UNKNOWN` com o campo `terminal`: referência inexistente no corpo, E22), com a referência do servidor (`[a-z]{32}`) como `providerReference` e validade de 1 a 60 min (padrão `PT5M`), a linha `terminal_operation` e um único pedido `START_TERMINAL_OPERATION` (índice único por intenção). `sendTerminalOperation` envia depois que a transação retorna; a order leva `external_reference` e `X-Idempotency-Key` iguais à referência do pedido. O id da order (`^ORD[0-9A-Z]{1,32}$`) é o `remote_ref` do pedido. A conciliação de uma escrita incerta busca as orders da referência: exatamente uma que casa grava `SENT`; nenhuma reenvia com a mesma referência só com a intenção ainda pendente e não vencida; duas, ou uma que não casa, não reenviam nada. O reenvio de um pedido marcado cuja intenção venceu ou fechou depois da busca é `UNKNOWN_OUTCOME` e mantém a marca. Envio, consulta e conciliação vão pelo provedor **da intenção** (`PaymentProviders.terminals(code)`), nunca pela seleção (RF-PAG-06).
- **Confirmação pela consulta (D5).** `TerminalOperationChecks.check` (fora de transação) consulta a order gravada e só a aceita se ela casa: o id gravado, a nossa referência, o terminal gravado e o valor da intenção na order e no pagamento (`amount`, nunca `paid_amount`). A última situação vista fica em `terminal_operation` (`last_state`, `last_final`). Aprovada, com a intenção travada (a mesma trava do TEF e da expiração): intenção `PENDING` → a venda em `payments.card_transaction` (`SMART_POS`, `SALE`, `PROVIDER`, o apelido, o código do provedor em `acquirer`, `provider_payment_id`, bandeira, 4 últimos e autorização normalizados para o M3, `RECORDED`, sem `reported_by`), a intenção `SUCCEEDED` com a referência do servidor mantida e o instante da aprovação limitado a `[criação, agora]`, e um `PaymentSucceeded`; intenção já final (`EXPIRED`, `FAILED`, ou `SUCCEEDED` por outro pagamento da mesma order) → a venda `DISCREPANCY` e a divergência `CARD_APPROVED_AFTER_FINAL` (a da E03), uma por pagamento (o mesmo pagamento visto de novo não grava nada). Recusada (`failed`) ou cancelada (`canceled`, `expired`) com a intenção `PENDING` → `FAILED` com `SMART_POS_DECLINED` ou `SMART_POS_CANCELED`, sem venda. O `card.first_digits` da resposta nunca é lido; nenhum texto do provedor vai a log, trilha, evento ou tabela.
- **Intenção segura (D5).** A order que não casa (outra referência, outro terminal, outro valor) é uma observação definitiva: nada gravado na intenção nem na venda, e a intenção fica **segura** (`terminal_operation.held_reason = MISMATCH`; os outros motivos são `UNKNOWN_STATE` e `ORDER_NOT_RECORDED`, `held = true` em `terminalOperation`), fora da verificação automática e sem vencer, à espera da conciliação (E05), como a intenção segurada por divergência do Pix. A resposta que não se entende (`UNKNOWN_OUTCOME`: situação não mapeada como `refunded` ou `action_required`, aprovada sem pagamento, id fora do formato ou com cara de PAN) não grava nada: a intenção segue consultada na cadência máxima (30 min), sem vencer, e só fica segura (`UNKNOWN_STATE`) ao fim da janela: a pendente depois da validade mais a `late-notice-window`; a vencida ou a confirmada (por exemplo, um segundo pagamento `processed` acrescentado à order, ou a order `refunded` ou `action_required` depois da confirmação ou do vencimento) quando uma consulta cai nos últimos 60 min (`fim − 2 × 30 min`, E22) da `late-notice-window` do vencimento ou da confirmação, visível na leitura (`held`): com o job rodando, pelo menos uma consulta cai nessa zona, mesmo com a cadência atrasada pelo próprio job. *Custo aceito:* só o job parado nesses 60 min deixa a intenção ser largada sem ficar segura, só com os avisos de log anteriores. A falha de transporte só anda a cadência.
- **Expiração e aprovado tardio, com o polling ligado ou não (D6).** Vencida além da margem (`zeny.payments.smart-pos.expiry-grace`, `PT2M`): pedido `SENT` com a order pendente → `expire(NotPaid)` (a order segue viva no terminal até a E19 cancelá-la); pedido nunca marcado nem enviado → `NeverSent`, sem consulta; marcado e nunca `SENT` (e com a marca no ambiente atual) → busca a order pela referência: nenhuma → `NotFound`; exatamente uma que casa → gravada no pedido pela conciliação do `PaymentRequestSender` e aplicada como a consulta (aprovada confirma; pendente vence já com a order gravada); gravada com outro id (a busca da conciliação achou outra order), a gravada é consultada; se o pedido não a gravou, ela segura a intenção (`ORDER_NOT_RECORDED`, com aviso no log) só com o pedido `FAILED` ou `DISMISSED` com a marca (as tentativas se esgotaram ou ele foi dispensado, e a conciliação só toma pedido pendente), qualquer que seja a situação da order; nos outros casos (a conciliação tomada por outra execução, sem prova, o provedor sem conexão) espera a verificação seguinte; duas, ou uma que não casa, esperam, e com o pedido `FAILED` ou `DISMISSED` com a marca seguram a intenção do mesmo modo (`ORDER_NOT_RECORDED`: o pedido esgotado não gravou order nenhuma, e sem segurar a busca seguiria sem fim, E22); a busca que não se entende segue a regra da resposta desconhecida (segura só depois da validade mais a janela). A intenção `EXPIRED` com a última order vista não final, ou nenhuma vista com a order gravada depois do vencimento (a conciliação a achou), segue consultada pelo job dentro da `late-notice-window` (`P1D`), com ou sem aviso: o aprovado vira divergência, e a order final sem pagamento encerra as consultas. A intenção `SUCCEEDED` com a order enviada também segue consultada pelo job, com o polling ligado ou não e sem aviso, na cadência máxima (30 min) e dentro da `late-notice-window` da confirmação, só para achar outro pagamento aprovado na mesma order (vira divergência `CARD_APPROVED_AFTER_FINAL` uma vez, sem segundo evento); ela nunca muda, e depois da janela para (RNF-02: nenhum aprovado tardio depende do webhook).
- **Venda na `card_transaction` (D7).** Migração `V2026_11_27_1400`: coluna `provider_payment_id` (`^[A-Z0-9]{1,40}$`, nula), `mode IN ('TEF','SMART_POS')`, `source IN ('CLIENT_REPORT','PROVIDER')`, coerência por modo (TEF ⇔ `CLIENT_REPORT`, aprovado com NSU, sem `provider_payment_id`; Smart POS ⇔ `PROVIDER`, sem NSU, aprovado com `provider_payment_id`) e índice único `(provider_payment_id, kind)` onde não é nulo. Nenhuma linha reescrita; a tabela segue *append-only*.
- **Cadência e job (D8).** `payments.terminal_operation` guarda a cadência (`next_check_at`, `checks`, `requested_at` para o aviso da E22), a última situação vista e o motivo de estar segura; o apelido, o id do terminal e a criação nunca mudam (trigger). A próxima verificação em `max(30 s, min(idade / 10, 30 min))`. Job `payments-terminal-checks` (§13). `TerminalOperationStore.markRequested(provedor, order, agora)` marca para já a intenção `PENDING`, ou `EXPIRED` ou `SUCCEEDED` dentro da janela, e não segura, do provedor e da order: é o que o webhook do terminal chama (abaixo).
- **Devolução (D9).** O `refundSupport` de uma intenção Smart POS é `NOT_SUPPORTED` até a E19 (o estorno de cartão): o reembolso manual da H14 c passa.
- **Custos aceitos.** (a) A intenção segura fica `PENDING` até a conciliação (E05), sem vencer; a order que não casa pode ser lixo do provedor, mas confirmar ou vencer às cegas seria pior. (b) A situação desconhecida é consultada a cada 30 min por até a validade mais 1 dia antes de segurar. (c) A order pendente de uma intenção vencida segue viva no terminal até a E19 cancelá-la: um aprovado nela vira divergência, nunca pagamento. (d) O pedido marcado que esgotou as tentativas ou foi dispensado (`FAILED` ou `DISMISSED` com a marca) e cuja busca acha a order não é gravado pela verificação (a conciliação só toma pedido pendente): a intenção fica segura (`ORDER_NOT_RECORDED`) para a conciliação, qualquer que seja a situação da order (aprovada, pendente ou recusada), e também quando a busca acha duas orders ou uma que não casa; um `retry` antes disso a grava normalmente. (e) A trava do job (`PT10M`) pode vencer numa rodada lenta, e outra instância roda junto: só repete consultas (a verificação é idempotente). (f) A intenção confirmada é consultada a cada 30 min por 1 dia depois da confirmação (cerca de 48 consultas por venda), inclusive com `polling-enabled=false`, para achar outro pagamento aprovado na mesma order sem depender do aviso; a cota e o limite de taxa do adquirente real ficam para a E10.

#### Webhook do terminal e terminais Smart POS (M7 E22)

- **Webhook do terminal (D1).** `POST /api/v1/payments/webhooks/{code}/terminal` (`receiveTerminalWebhook`), no mesmo realm `payments-webhook` e com o mesmo segredo do webhook do provedor do Pix (`paymentsWebhookToken`, §8.1): `401` sem segredo válido, `403` com o segredo de outro provedor, a mesma conferência do webhook Pix (função comum `requireWebhookOwner`). O corpo é o da notificação de order, `{"type":…,"action":…,"data":{"id":"ORD…"}}`, e só o `data.id` é lido, como texto estrito (`StrictJsonString`, `^[A-Za-z0-9]{1,40}$`; número, booleano, objeto ou lista é `400`); o id fora do formato de order (`^ORD[0-9A-Z]{1,32}$`) é ignorado; `data` ausente ou nulo, ou `data.id` ausente ou nulo, é ignorado com `204` (como o item Pix sem `txid`, para o provedor não desativar o webhook). O limite de 16 KiB (`413`) é o do `PixWebhookBodyLimit`, que vale para os dois controllers do realm. O corpo nunca vai a log nem trilha.
- **Só um gatilho.** `TerminalWebhooks.receive` (sem transação) confere a credencial, marca numa transação própria a verificação das intenções do provedor cujo pedido gravou a order (`TerminalOperationStore.markRequested`) e, depois que ela retorna, despacha cada intenção marcada ao executor `paymentsPixChecksExecutor` com um conjunto em voo próprio (o aviso repetido enquanto a verificação está na fila ou no ar não enfileira outra); com o executor cheio, a intenção fica marcada e o job `payments-terminal-checks` a atende. Só a consulta da order (`TerminalOperationChecks`) confirma; o aviso de uma operação já confirmada dentro da janela consulta de novo e nada confirma outra vez. O executor (2 threads, fila de 50, ator sistema) passa a servir os dois webhooks: uma rajada de avisos do terminal empurra o Pix para o job, e o inverso (§13).
- **Custo aceito.** O `markRequested` casa só pelo `remote_ref` gravado: o aviso de uma order cuja resposta de criação se perdeu é ignorado com `204`, e quem a acha é a conciliação do pedido (E14) pela busca por referência.
- **Terminais para o cliente (D5).** `PaymentsApi.cardTerminals()` lista os apelidos de `zeny.payments.smart-pos.terminals` (`CardTerminalView(terminal)`, nunca o id remoto), vazia sem provedor de cartão escolhido ou sem conexão. O `billing` a serve em `GET /api/v1/card-terminals` (`listCardTerminals`, `billing.payments.receive`, `CardTerminalsController`): uma lista de objetos `CardTerminalResponse { terminal }` (objeto para poder crescer, como a lista de impressoras), só dos terminais Smart POS (os do TEF não são cadastrados no servidor), vazia sem provedor de cartão com conexão. O `billing` serve o recurso porque é o mesmo caso de uso e a mesma permissão de quem pede o recebimento, sobre a aresta `billing → payments` que já existe. *Alternativa descartada:* servi-lo no `payments.web` com uma permissão nova de `payments`, que daria à recepção uma permissão a mais.

#### Smart POS na conta (M7 E22)

- **Pedido de recebimento (D3).** `POST /folios/{folioId}/receipt-requests` com `CREDIT_CARD`/`DEBIT_CARD` e `card: {mode: SMART_POS, terminal}` (`billing.CardMode.SMART_POS`). O `terminal` (`@NoCardNumber`, `^[A-Z0-9_-]{1,32}$`) é obrigatório no `SMART_POS` e proibido no `TEF`: `400 VALIDATION_FAILED` em `card.terminal`, antes de qualquer trava. `ReceiptRequestService.request` repassa o modo e o apelido a `PaymentsApi.startCardIntent`: o `422 PAYMENT_CARD_PROVIDER_NOT_CONFIGURED` sobe como está; o `400 CARD_TERMINAL_UNKNOWN` (campo `terminal` no `payments`) sobe com o campo do corpo, `card.terminal`; nada é gravado nos recusados. Depois que a transação retorna, `ReceiptRequestCharges.send` envia a order (`sendTerminalOperation`) do pedido cuja intenção tem operação de terminal, com o tratamento do Pix: nenhuma exceção escapa, e a resposta sai `201` com o pedido relido (`card.requestStatus = PENDING` se o envio falhou; o job da E14 envia depois), sem `500` guardado pela `Idempotency-Key`.
- **`card-result` e leitura (D4).** O `card-result` de um pedido cuja intenção tem operação de terminal é `409 RECEIPT_REQUEST_NOT_TEF`, sem chamar o `payments`. O `CardResponse` ganha `chargeStatus` (`ReceiptChargeStatus`, `x-extensible-enum`, como no Pix: a situação da intenção, também no TEF), para a recepção saber se espera ou abre outro pedido: a recusa (`SMART_POS_DECLINED`), o cancelamento ou o vencimento no terminal deixam o pedido `AWAITING_PAYMENT` (regra da E15). No Smart POS, `mode = SMART_POS`, `terminalId` = o apelido (já antes da venda, pela `terminalOperation`), `acquirer` = o código do provedor depois da venda e `verification = PROVIDER_CONFIRMED` (valor novo do `x-extensible-enum`: confirmado pela consulta ao adquirente; a E05 acrescenta o conferido do TEF). **Só na leitura do pedido de recebimento** (nulos no `PaymentResponse`, que compartilha o `CardResponse`, e no TEF): `requestStatus` (a situação do envio da order, `ReceiptChargeSending`, o nome do Pix) e `held` (a intenção segura), com o sentido escrito no contrato por combinação com `chargeStatus`: `PENDING` + `held` → não cobrar de novo, esperar a conciliação; `EXPIRED`/`FAILED` + `held` → o dinheiro pode ter saído, um novo pedido só depois de conferir; `SUCCEEDED` + `held` → o pagamento vale, e a conciliação confere o que o adquirente mostrou depois. No pagamento, `chargeStatus` é sempre `SUCCEEDED` (a venda `RECORDED` confirmou a intenção).
- **Registro na conta.** Continua pelo `PaymentSucceededListener` (H4), pelo webhook do terminal ou pelo job, uma única vez (a trava da intenção e o índice da venda por pagamento do provedor; o webhook e o polling simultâneos dão um pagamento e um evento), com as referências da venda `RECORDED` (autorização, bandeira e 4 últimos; NSU nulo).
- **Custo aceito (N+1).** A leitura de um pedido de cartão faz três chamadas ao `payments` (a intenção, a operação de terminal e as transações de cartão), e as listas de pedidos fazem isso por linha; a lista de pagamentos segue com uma (as transações de cartão), porque a venda gravada já traz o modo, o apelido e a origem. É o N+1 já aceito na E15 e na E03, deixado para a E05.
- **O custo (e) da E03 deixa de valer:** o modo do pedido ainda sem venda sai da operação de terminal (`SMART_POS` se a intenção tem uma, senão `TEF`), sem coluna nova no `billing`.

---

## 13. Jobs agendados

São Spring `@Scheduled` com **ShedLock** (JDBC), que evita execução duplicada mesmo após um restart no meio do job.

Uma exceção que escapa de um job, inclusive a falha da trava do ShedLock com o banco fora, é logada pelo tratador de erro do agendador do `shared` com o nome da tarefa e só a classe da exceção e das causas, sem a mensagem, que pode trazer valores do banco (§16). Decisão do usuário, 2026-11-13, H12 do M6, implementada pela M6 E18. Alternativa descartada: um `try/catch` por job, que cada job novo precisaria repetir.

- **Agendador** (M6 E18, decisão (f)): o tratador é o `JobErrorLoggingTaskScheduler` (`shared/infrastructure/scheduling/ScheduledJobErrors.kt`), um `ThreadPoolTaskScheduler` montado pelo `ThreadPoolTaskSchedulerBuilder` do Boot (mantém o `spring.task.scheduling.*`) e registrado como o bean `taskScheduler` com `defaultCandidate = false`, a convenção dos executores do fechamento (`EndOfDayExecutionConfiguration`). Ele loga em `ERROR` `Job <Classe.método> falhou: <Classe>[ <- <Causa>…]`. Consequências:
  - o `@Scheduled` o acha por ser o único `TaskScheduler`, e o nome `taskScheduler` impede o Boot de montar um segundo; como não é candidato padrão, o `applicationTaskExecutor` do Boot (dos `@Async` e dos ouvintes do Modulith) continua existindo, e injetar o agendador pede `@Qualifier("taskScheduler")`;
  - o nome logado é o `toString()` do `Runnable`; uma tarefa avulsa (`execute`, `submit(Runnable)`, `schedule…`) tem a falha logada e engolida, e o `Future` dela termina sem erro;
  - ligar *virtual threads* (`spring.threads.virtual.enabled`) não troca mais o agendador.

  Alternativa descartada: `spring.task.execution.mode: force` com um bean `taskScheduler` comum, da execução anterior da E18. Ele mantinha o `applicationTaskExecutor`, mas deixava dois beans `Executor` candidatos padrão no contexto (injetar `Executor` ou `TaskExecutor` sem qualificador falharia no boot). Um `TaskDecorator` também não serve: no Spring 7.0.10 ele recebe o *future* e não chega ao nome do job.
- **Logger do ShedLock** (M6 E21, que troca a decisão (d) da E18): o `JdbcTemplateStorageAccessor` loga a `DataAccessException` da trava com a mensagem do JDBC (§16), e o `ShedLockLogFilter` (`shared/infrastructure/scheduling/`, um `TurboFilter` do Logback) descarta só os eventos desse logger que trazem exceção, seja como `Throwable` do evento, seja como parâmetro (num filtro de turbo ela chega em `params`). A linha sem exceção, como o "Unlock failed after 10 attempts", volta a aparecer, e a trava que não se solta deixa de ficar presa sem sinal no log: o custo do `OFF` da E18 (decisão (d)) deixa de existir. O `ShedLockLogFilterInstaller`, listener de `META-INF/spring.factories`, instala o filtro depois que o Boot inicializa o logging, porque um filtro de turbo registrado antes some na reinicialização; um `logback-spring.xml` foi descartado porque o `console-appender.xml` do Boot perderia a saída estruturada (ECS) do `prod`. Ao subir o ShedLock, rever também o `KeepAliveLockProvider`, que em versões novas loga a exceção e que o fechamento usa.

Os webhooks dos provedores de pagamento (Pix, M7 E02, e terminal, M7 E22) disparam as verificações no executor `paymentsPixChecksExecutor` (`defaultCandidate = false`, 2 threads, fila de 50), compartilhado pelos dois; o que não couber fica marcado para os jobs `payments-pix-checks` e `payments-terminal-checks`.

| Job | Frequência padrão |
|---|---|
| Fechamento do dia: etapas persistidas, **idempotente e retomável**. Cada etapa checa o que já fez (ex.: diária de `(reserva, data, origem=EOD)` já lançada). Etapas, na ordem (M6 E11 e E13): `no-show`, `pending-departures`, `room-charges`, `block-release`, `provisional-expiry`, `card-pre-authorizations`, `occupied-rooms-dirty`, `daily-statistics` (snapshot diário do `reporting`), `end-of-day-reports` (PDF do dia arquivado pelo `reporting`), `end-of-day-pending` (as pendências do fechamento) e, por último, `advance-business-date`. | Diário, no horário do hotel: gatilho de 1 min (`end-of-day-trigger`) que decide pelo `endOfDayTime` no fuso do hotel e pela janela (`zeny.endofday.trigger.catch-up-window`, 24 h por padrão; depois dela, só manual); a execução roda sob a trava global `end-of-day-run` (com *keep-alive*), uma de cada vez, e há uma única execução por data; a `RUNNING` interrompida é retomada, a `FAILED` só pela retomada manual |
| Envio de ARI pendente; pull de reservas do channel manager | 1–5 min |
| Verificação das cobranças Pix (`payments-pix-checks`, M7 E02): as devidas pela cadência de cada cobrança (30 s a 30 min), as mais atrasadas primeiro, até 50 por execução; com o polling desligado, só as avisadas pelo webhook e as vencidas; confirma pela consulta, vence com prova e atende o aviso tardio (§12.2); trava de até 30 min (`lockAtMostFor`) | 1 min |
| Verificação das devoluções Pix (`payments-refund-checks`, M7 E16): as devoluções pedidas e devidas pela cadência (30 s a 30 min), as mais atrasadas primeiro, até 50 por execução; confirma ou recusa pela consulta e recusa a nunca enviada com prova (§12.2); trava de até 30 min (`lockAtMostFor`) | 1 min |
| Expiração das intenções TEF (`payments-tef-expiry`, M7 E03): a intenção `PENDING` do provedor `TEF` com a validade passada vence sem consulta (o TEF não tem provedor), as mais vencidas primeiro, até 50 por execução (`zeny.payments.tef.expiry.batch-size`), cada uma isolada; vence pela mesma trava que o reporte do terminal toma, então o aprovado que chega depois vira a divergência `CARD_APPROVED_AFTER_FINAL` (§12.2); trava de até 10 min (`lockAtMostFor`) | 1 min |
| Verificação das operações de terminal Smart POS (`payments-terminal-checks`, M7 E18): as devidas pela cadência de cada operação (30 s a 30 min), as mais atrasadas primeiro, até 50 por execução (`zeny.payments.smart-pos.checks.batch-size`), cada uma isolada, nunca as seguras; com o polling desligado (`zeny.payments.smart-pos.polling-enabled`), só as avisadas, as vencidas, as do aprovado tardio e as confirmadas dentro da janela; confirma, recusa, vence com prova, segura a order que não casa e acha o aprovado tardio da intenção vencida e outro pagamento aprovado na order da intenção confirmada (esta na cadência de 30 min), dentro da `late-notice-window` (§12.2, "Cartão Smart POS (M7 E18)"); trava de até 10 min (`lockAtMostFor`) | 30 s |
| Polling de status fiscal (quando sem webhook) | 30 s–2 min |
| Reprocessamento de eventos com falha no outbox (backoff de 1 min a 1 h, abandono após 24 h) | 1 min |
| Expurgo das publicações concluídas do outbox (há mais de 7 dias) | 1 h |
| Horizonte do inventário por tipo e data (cria as datas até 730 dias e refaz o total e o OOO) | Diário |
| Expiração de pré-reservas | 5 min |
| Envio das submissões à FNRH (`fnrh-submissions-send`, M5 E08): a cabeça da fila de cada reserva, com backoff de 1 min a 1 h e `FAILED` na 8ª tentativa | 1 min |
| Envio dos pedidos ao provedor de pagamento (`payments-requests-send`, M7 E14): os pedidos devidos dos provedores com conexão, até 50 por execução, cada um tomado com prazo; com a marca de escrita em curso, consulta antes de repetir; backoff de 1 min a 1 h e `FAILED` na 8ª tentativa; trava de até 1 h (`lockAtMostFor`), como a da FNRH | 1 min |
| Manutenção da fila de impressão (`printing-jobs-maintenance`, M5 E10): reenvio dos `SENT` sem confirmação e o limite de tentativas, validade dos `PENDING`, jobs de impressora inativa ou de agente desativado e expurgo do conteúdo | 1 min |
| Aviso do prazo de guarda dos achados (`housekeeping-lost-found-expiry`, M6 E06): avisa uma vez cada item guardado e vencido a quem tem `housekeeping.lostfound.manage` (tipo `housekeeping.lost-found-expired`, só com o id, a UH ou área e a data em que foi achado), sem dar destino ao item | Diário |
| Renovação de pré-autorizações perto do vencimento | No fechamento |
| Geração de preventivas, faxinas programadas e rotinas de checklist | Após `BusinessDateAdvanced` |
| Alertas de estoque mínimo | Por evento, com consolidação diária |
| Expurgo dos dados sensíveis da FNRH (M8 E16) | Semanal |
| Anonimização de perfis por prazo (M10 E13) | Semanal |

---

## 14. Arquivos e impressão

**Arquivos**

- O módulo `files` usa a API S3: MinIO no compose, ou S3/R2/B2 na nuvem. A aplicação acessa o bucket com um usuário de serviço com política só dele, nunca com o root.
- Chaves organizadas por módulo e finalidade (`<módulo>/<finalidade>/<id>`); o registro dono fica nos metadados (schema `files`).
- Download só por URL assinada de curta duração (5 min por padrão, no máximo 15). Anexo comum: URL pré-assinada direto ao bucket (no compose, pelo proxy). Anexo sensível: cifrado antes de ir ao bucket (§8.3) e servido só pelo servidor, que decifra, por uma URL assinada pelo próprio servidor; a emissão e cada download vão para a trilha de auditoria.
- Limites de tamanho e tipo por finalidade, declarados em código pelo módulo dono; o tipo é detectado pelo conteúdo, não pela extensão.
- Ciclo de vida (M2 E11): o módulo dono vincula, desvincula e apaga os anexos pela `FilesApi`; o anexo apagado fica marcado na linha (a trilha o referencia) e o objeto sai do bucket depois do commit. Um anexo sem vínculo há mais de 24 h (configurável) é expurgado por um job, com cada expurgo na trilha (ator sistema). O upload aceita um id gerado pelo cliente (`clientFileId`), que torna a repetição segura para o app offline. Finalidades marcadas (as fotos de checklist) têm a imagem JPEG/PNG regravada no servidor, sem metadados EXIF/GPS e com o lado maior limitado.
- XMLs fiscais e de NF-e de entrada também são guardados aqui.

**Impressão**

- O **agente de impressão** é um cliente leve, em repositório próprio, instalado num computador da LAN. Ele:
  - autentica com credencial de serviço;
  - mantém uma conexão SSE com o servidor;
  - recebe `PrintJob`s;
  - imprime em ESC/POS (térmicas) ou PDF (A4);
  - confirma cada job.
- O servidor renderiza os documentos (PDF, ou comandos ESC/POS a partir de templates) e reenvia jobs não confirmados.
- **Fila e entrega** (M5 E10, módulo `printing`): o módulo dono do documento enfileira pela `PrintingApi` (teto `zeny.printing.max-content-bytes`, 5 MiB); a rota manual `POST /api/v1/print-jobs` aceita até `zeny.printing.max-manual-content-bytes` (700 KiB), abaixo do limite de corpo da idempotência com o base64. O job nasce `PENDING` com uma **posição** (sequence), passa a `SENT` quando reivindicado por um agente (`attempts + 1`, `sent_at`, `delivered_to`) e termina `PRINTED` ou `FAILED` pela confirmação (`failureCode` opcional, `[A-Z][A-Z0-9_]{0,49}`, nunca texto livre). Só entram na entrega os `PENDING` de impressoras **ativas** do agente autenticado, em ordem de posição e sem filtro de posição. A reivindicação é atômica (`SELECT … FOR UPDATE SKIP LOCKED`, com `version`), então duas conexões nunca levam o mesmo job.
- **Protocolo do agente** (contrato com o repositório do agente): SSE em `GET /print-agents/me/jobs/stream` ou long-poll em `GET /print-agents/me/jobs?wait=` (0 a 30 s, padrão 25; sem job até o fim, `200 []`). O long-poll despejado pelo limite de conexões, ou encerrado na parada do servidor, também responde `200 []` na hora: o agente não deve tratar a lista vazia como sinal para repetir sem pausa. Se o servidor já fechou a resposta por tempo quando os jobs são reivindicados, ele os devolve a `PENDING` sem gastar tentativa; a resposta que se perde no caminho depois de enviada não tem esse retorno, e o job só volta pelo `ack-timeout`, gastando uma tentativa. O evento SSE é `job`, com `id` igual à posição e `data` JSON com `id`, `printerId`, `documentType`, `mediaType`, `attempts` e `createdAt`; o conteúdo vem de `GET …/jobs/{id}/content` (só o job `SENT` entregue àquele agente). `: heartbeat` a cada 15 s mantém a conexão. Na conexão o servidor reenvia os `SENT` sem confirmação de posição maior que o `Last-Event-ID` (todos, sem ele; um valor não numérico vale como ausente) e reivindica os `PENDING`. O stream escreve `: ping` antes de cada reivindicação, reivindica **um job por vez** e, se a escrita falha, não reivindica; o job cujo envio falha volta a `PENDING` sem gastar tentativa (`printing.job.release`). Há no máximo **um stream por agente** (um novo despeja o anterior); `zeny.printing.max-connections-per-agent` (2) vale só para os long-polls. O stream acaba depois de `stream-max-duration` (30 min), quando o agente deixa de ser válido (inativo ou token trocado) e na parada do servidor. A confirmação (`POST …/jobs/{id}/ack`, corpo `{result: "PRINTED"|"FAILED", failureCode}`, `204`) exige `result` como texto; job de impressora do agente que não está `SENT` entregue a ele é `409 PRINT_JOB_NOT_ACKNOWLEDGEABLE`, e só o de impressora de outro agente ou inexistente é `404`. Na reentrega de um job já impresso, o agente deduplica pelo id e confirma de novo sem imprimir.
- **Reenvio, validade e guarda do conteúdo** (valores em `zeny.printing.*`): sem confirmação em `ack-timeout` (2 min), o `SENT` volta a `PENDING` com posição nova (passa do `Last-Event-ID`); na reivindicação de número `max-attempts` (3) sem confirmação, vira `FAILED` com `ACK_TIMEOUT`. O `PENDING` mais velho que `pending-ttl` (24 h) vira `FAILED` com `EXPIRED`. Os `PENDING` e `SENT` de impressora desativada, ou de impressora ativa de agente desativado, viram `FAILED` com `PRINTER_INACTIVE`. O conteúdo é apagado (`NULL`, `content_purged_at`) `content-retention` (24 h) depois do fim; o expurgo repetido não move o instante. Confirmação e manutenção travam a linha, então quem chega depois vê o estado novo. Sem alerta de falha: o `printing` só depende de `shared`, `hotel` e `files` (§3.1) e não chama `notifications`; o `FAILED` fica na lista e na métrica `zeny_printing_jobs{status}` (§13, `PENDING` e `SENT` na fila e `FAILED` só dos terminados dentro de `content-retention`). Resíduo conhecido: com a conexão meio aberta e o agente fora do ar, um job pode virar `FAILED` com `ACK_TIMEOUT` em cerca de 6 min.
- **Documentos** (M5 E11, módulo `printing`): o módulo dono pede a renderização pela `PrintingApi` (`render(DocumentRequest, DocumentFormat)` e `print(DocumentRequest, printerId)`, que devolve o id do job; o formato sai do `PrinterKind`: `A4_PDF` gera PDF e `THERMAL_ESCPOS`, ESC/POS; o `documentType` do job é o código do template). O `printing` não conhece modelo de negócio: o dono manda só `DocumentRequest(templateCode, model)`, com o modelo como `Map<String, Any?>` de folhas `String`, `Number`, `Boolean`, `LocalDate`, `LocalTime`, `Instant`, `Money`, `Percent` ou `null` e mapas e listas aninhados, até 32 níveis (outro tipo, modelo mais fundo ou cíclico é `IllegalArgumentException`).
  - **Templates por dono:** cada módulo dono publica um bean `ModuleDocumentTemplates` (o objeto e o `@Bean` ficam no arquivo do serviço do documento, na `application`), com `DocumentTemplate(code, title, xhtmlTemplate, textTemplate)`. O `code` é `<módulo>.<documento>` (`frontdesk.registration-card`, `billing.statement`, `reservations.confirmation`) e os arquivos ficam em `src/main/resources/templates/<módulo>/` (`.xhtml` para o PDF, `.txt` para o ESC/POS). O `DocumentTemplateCatalog` recusa a partida com código repetido, prefixo de outro módulo, código fora do padrão, caminho fora de `templates/<módulo>/` ou template inexistente. O template de dono não leva `<style>`: o CSS fica no `<head>` do layout, com classes genéricas (`table.lines`, `td.amount`, `.muted`, `.total`, `h1`, `h2`) que os documentos reaproveitam.
  - **Layout padrão:** o `printing` envolve o corpo do dono em `templates/printing/layout.xhtml` (só PDF): cabeçalho com nome fantasia, razão social, CNPJ, Cadastur, inscrição municipal, endereço e logotipo; rodapé com o título, "Emitido em dd/MM/yyyy HH:mm" no fuso do hotel e "Página X de Y". O corpo entra por um único `th:insert="~{${bodyTemplate} :: body}"`. Hotel não configurado: cabeçalho só com "Hotel" e sem logotipo, sem erro.
  - **Construções proibidas nos templates:** `th:utext`, o inline sem escape `[( … )]`, o pré-processamento (`__…__` em atributo `th:*` ou em `[[…]]`, e `__${`, `__*{`, `__#{`, `__@{`, `__~{` em qualquer lugar) e `th:insert`/`th:replace`/`th:include` com `${` (fora a linha do layout). O contexto só tem `document` (o modelo, limpo), `hotel`, `logo`, `fmt`, `issuedAt`, `title` e `bodyTemplate`. Um teste varre os templates.
  - **Limpeza do texto:** toda `String` do modelo e dos textos do perfil do hotel é normalizada para NFC; os caracteres de controle (`Cc`, inclusive `\n`, `ESC` e `GS`) viram espaço, os de formatação (`Cf`, como marcas bidi e largura zero) são removidos e os espaços repetidos colapsam. No ESC/POS, o texto renderizado pelo modo TEXT (que escapa como HTML) tem as entidades desfeitas numa passagem só, antes da codificação; o `.txt` não escapa nada à mão. No PDF (fontes base-14, WinAnsi), o que o `windows-1252` não codifica vira `?`; no ESC/POS, o que o IBM850 não codifica é decomposto (NFD), perde as marcas e, se sobrar, vira `?`. Não há fonte embutida (nome em escrita não latina sai com `?`; embutir uma TTF resolve depois). O escape do Thymeleaf protege a marcação, e a limpeza protege o ESC/POS contra injeção de comando.
  - **Sem recurso externo:** os templates são XHTML em `TemplateMode.XML`; o `HtmlPdfRenderer` faz o *parse* com um `DocumentBuilderFactory` seguro (sem DTD nem entidade externa, `FEATURE_SECURE_PROCESSING`) e o resolvedor de URI do openhtmltopdf só aceita `data:`. `http:`, `https:`, `file:`, `jar:` e caminho relativo são recusados sem acesso (sem SSRF nem leitura de arquivo local).
  - **ESC/POS:** `ESC @`, `ESC t 2` (IBM850), cabeçalho centralizado só com texto (**sem logotipo**), corpo do template de texto quebrado por palavra em **48 colunas** (80 mm, fonte A; `ESC_POS_COLUMNS`), rodapé com título e instante de emissão, 4 avanços de linha e corte parcial. A linha `---` do template vira uma régua de `-`. A composição fica em `EscPosDocument`.
  - **Logotipo:** lido pela `FilesApi.readContent` (só anexo comum, da finalidade e do dono informados; o sensível é recusado) com o id do hotel de `HotelApi.profile()`, **numa transação própria** (`REQUIRES_NEW`, `readOnly`), para que uma falha não deixe a transação de quem chama como *rollback-only*. Qualquer falha (`WEBP`, imagem ilegível, maior que 2 MB, objeto ausente) gera o documento **sem logotipo**, com `WARN`, nunca erro. O logotipo é **reduzido** (lado maior até 400 px, regravado em PNG, sem ampliar) antes do `data:` URI, o que limita o peso por página.
  - **Trilha:** o `print` de cada dono é caso de uso `@Audited` + `@Transactional` (`frontdesk.registration-card.print`, `billing.statement.print`, `reservations.confirmation.print`), com retrato só de ids (nunca o texto do documento); o `GET …/pdf` é leitura, sem trilha. A renderização ocorre dentro da transação de escrita do dono.
- Fallback: clientes desktop podem imprimir localmente o PDF devolvido pela API.

---

## 15. Implantação

### 15.1 Componentes (docker compose)

```mermaid
flowchart LR
  subgraph HOST["Host Docker (VPS ou servidor no hotel)"]
    proxy["proxy<br/>Caddy · TLS automático"]
    api["api<br/>Spring Boot · JRE 25"]
    db[("db<br/>PostgreSQL 18")]
    storage[("storage<br/>MinIO")]
    backup["backup<br/>pgBackRest"]
    mirror["storage-mirror<br/>mc mirror"]
    prom["prometheus<br/>regras de alerta"]
    am["alertmanager<br/>e-mail SMTP"]
  end
  clients(("Clientes /<br/>Internet")) --> proxy --> api
  api --> db
  api --> storage
  backup --> db
  db -->|WAL contínuo| offsite[("Armazenamento externo<br/>S3 / B2")]
  backup -->|base completa diária| offsite
  storage --> mirror -->|espelhamento| offsite
  prom -->|raspa /actuator/prometheus| api
  prom -->|raspa backup:9188| backup
  prom --> am -->|e-mail| mailbox(("Caixa de entrada<br/>do destino"))
```

O `db` usa a imagem de `docker/postgres/Dockerfile` (`postgres:18` com o pgBackRest) e arquiva o WAL (`archive_command`, `archive_timeout`); o `backup` é um *sidecar* do `db` que cria o *stanza* e faz a base completa; o `storage-mirror` espelha o bucket de anexos com `mc mirror --watch`. O `prometheus` raspa a `api` (`/actuator/prometheus`, que o proxy não repassa) e o `backup` (`backup:9188`) e avalia `docker/prometheus/alerts.yaml`; o `alertmanager` entrega por e-mail (D19, M8 E18). Nenhum dos dois publica porta, e o `alertmanager` fica numa rede só com o `prometheus` (a `api` não o alcança). Em desenvolvimento, o destino externo é o `backup-target` (um segundo MinIO com TLS, profile `backup-target-local`, com `backup-target-certs` e `backup-target-init`); em produção (D20, M8 E11), o S3 da nuvem e o profile fica desligado. A restauração tem o override `docker/backup/compose.restore.yaml` (serviços de uso único `restore-db` e `restore-files`).

**Produção na VPS (M8 E11).** O override `docker/compose.prod.yaml` (`docker compose -f docker/compose.yaml -f docker/compose.prod.yaml up -d`) fixa o profile `prod` da `api` (sem Swagger UI, sem `/v3/api-docs`, nenhum provedor falso, FNRH não configurada, actuator só com liveness, readiness e prometheus), troca o Caddyfile local por `docker/caddy/Caddyfile.prod` (HTTPS por Let's Encrypt para `ZENY_DOMAIN`, HSTS, log de acesso sem query string, `/api/v1/stream` sem buffer e sem tempo limite configurado no proxy; as rotas ficam em `docker/caddy/routes.caddy`, o mesmo trecho do Caddyfile local), publica **só 80/tcp e 443/tcp, ambas do `proxy`**, e dá às imagens a tag `ZENY_VERSION` (o rollback é trocar a tag) e rotação ao log do Docker; torna obrigatório o destino dos alertas (`ZENY_ALERT_EMAIL_TO`, `_EMAIL_FROM`, `_SMTP_HOST`, `_SMTP_USERNAME` e `_SMTP_PASSWORD`) e fixa o TLS do SMTP. As sessões da aplicação no banco levam `idle_in_transaction_session_timeout=60s` e `lock_timeout=10s`; a exceção é a transação de cada etapa do fechamento (M8 E20, `EndOfDayRunTransitions.complete`), que sobe o primeiro para 30 min só nela (`SET LOCAL`, feito por `set_config('idle_in_transaction_session_timeout', …, true)` em `EndOfDayRunRepository`), porque fica ociosa enquanto o trabalho por item roda em `REQUIRES_NEW` e com 60 s seria encerrada pelo servidor no meio da etapa (o teto finito ainda derruba uma etapa presa e solta a trava de `endofday.run`; o custo no download offline está na §9). Atrás do proxy, o profile `prod` usa `server.forward-headers-strategy: native` (M8 E20), para a `api` montar as URLs que devolve (a de download de um anexo sensível, por exemplo) com o esquema e o host públicos, `https://<domínio>`: os `X-Forwarded-*` são lidos pelo `RemoteIpValve` do Tomcat, que só confia neles quando a conexão vem de IP privado, como o do Caddy na rede do compose; a `api` não publica porta, e a confiança depende de o Caddy sobrescrever os `X-Forwarded-*` que o cliente mandar (o comportamento padrão dele, sem `trusted_proxies`). A alternativa `framework` foi descartada: o `ForwardedHeaderFilter` do Spring aceita os cabeçalhos de qualquer origem. Os segredos ficam só no `docker/.env` do host (modo 600, modelo em `docker/.env.prod.example`), conferido antes do `up` por `docker/prod/preflight.sh`, que recusa configuração de teste; o smoke test é `docker/prod/smoke-test.sh` e a composição de produção é exercitada localmente, com a CA interna do Caddy, por `docker/prod/run-tls-test.sh`. O procedimento está em [`docs/operacao/implantacao.md`](operacao/implantacao.md).

**Imagem**

- Dockerfile multi-estágio: build com JDK 25, runtime com JRE 25 enxuto e camadas do Spring Boot.
- Usuário não-root.
- `HEALTHCHECK` em `/actuator/health/readiness`.

**Configuração**

- Variáveis de ambiente (12-factor) e profiles `local` e `prod`.
- Segredos (chave de cifragem, chave de assinatura JWT, credenciais do banco) via Docker secrets ou variáveis do host. **Nunca no repositório.**

**Migrações**

- Flyway roda no boot da `api`, com uma conexão própria do dono dos schemas (`ZENY_DB_MIGRATION_*`); a aplicação usa o papel restrito (§11). Com uma única instância, não há corrida.
- **Pendência (M8 E14, decidida em 2026-10-14):** as migrações passam a um job ou container de uso único com o dono dos schemas, e a `api` deixa de receber `ZENY_DB_MIGRATION_*`; até lá a `api` guarda as credenciais do dono, que no compose é o superusuário do container.

### 15.2 Nuvem vs. local

| Aspecto | VPS / nuvem | Servidor no hotel |
|---|---|---|
| TLS e acesso externo | Caddy com Let's Encrypt | Rede local. Acesso externo opcional via túnel (ex.: Cloudflare Tunnel). |
| Integrações | Webhooks habilitados | Modo pull/polling (§12) |
| Queda de internet do hotel | Recepção e PDV param (contingência com 4G); app operacional segue offline | Equipe interna segue; integrações acumulam no outbox e sincronizam na volta |
| Hardware e energia | Do provedor | Por conta do hotel (nobreak obrigatório) |
| Backup | WAL contínuo para storage externo | **Igual, e obrigatório fora do hotel** |

A decisão está tomada: **VPS na nuvem** (D20, SPEC Q-06 decidida em 2026-11-27); a coluna "Servidor no hotel" fica sem uso e só descreve o caminho descartado. O código é o mesmo nos dois casos; muda só a configuração. A contingência de internet do hotel (4G de reserva para a recepção e o PDV) está em `docs/operacao/implantacao.md`.

### 15.3 Backup e recuperação

- **PostgreSQL**: base completa diária e **arquivamento contínuo de WAL** com o **pgBackRest** (H7, decidida na E10 do M8) para storage externo, com repositório cifrado (`aes-256-cbc`), retenção de 7 bases completas, RPO ≤ 1h (`archive_timeout`, padrão 300 s, que o `db` e o `backup` limitam a 1..3600) e RTO ≤ 4h, medido pelo teste de restauração.
- **Arquivos**: espelhamento do bucket para storage externo (`storage-mirror`), com versionamento no destino e expiração das versões não correntes em 30 dias.
- **Imutabilidade do backup (decisão da E11 do M8):** versionamento ligado no bucket do repositório e no do espelho, com expiração das versões não correntes em 30 dias, e as credenciais do pgBackRest e do espelho **separadas** e **sem** `s3:DeleteObjectVersion`, `s3:PutBucketVersioning`, `s3:PutLifecycleConfiguration`, `s3:PutBucketPolicy` nem permissão de contornar retenção: uma credencial vazada apaga só a versão corrente, e a anterior fica 30 dias. Alternativa descartada: Object Lock, que depende do provedor e briga com o `expire` do pgBackRest e com o `--remove` do espelho. A configuração no provedor é ação do usuário (`docs/operacao/checklist-inauguracao-minima.md`).
- **Restauração testada** periodicamente em ambiente separado (`docker/backup/run-backup-test.sh`: ponto no tempo, anexos, valor cifrado e tempo medido), com o procedimento em [`docs/operacao/backup-e-restauracao.md`](operacao/backup-e-restauracao.md): restauração, verificação diária, periodicidade, chaves fora do servidor e o expurgo reaplicado depois de restaurar.

---

## 16. Observabilidade

- **Logs** estruturados em JSON (logging estruturado nativo do Spring Boot) com `traceId`, usuário e dispositivo. Dados pessoais e de cartão são mascarados. O número de cartão (PAN) sai só com os 4 últimos dígitos (`CardNumbers.mask`, M7 E21): no log estruturado (ECS e demais formatos), o `CardNumberJsonMembersCustomizer`, registrado em `logging.structured.json.customizer` no `application.yaml`, passa todo membro de texto do JSON (mensagem, MDC, `error.message`, `error.stack_trace`) pela máscara; o processador pula os membros estruturais (`@timestamp`, `traceId`, `spanId`, `trace.*`, `span.*`, `log.*`, `process.*`, `service.*`, `ecs.version`), para um id que passe no Luhn por acaso não sair ilegível. A máscara também esconde o grupo de 3 ou 4 dígitos (CVV) logo depois de um PAN mascarado. No texto (`local`), o `CardNumberLogMaskingInstaller` troca os conversores de mensagem e de exceção; custo aceito: cobre `%m`, `%ex` e `%wEx`, e não `%xEx`, `%rEx` nem `%X` (MDC no padrão); também não cobre um appender dentro de `AsyncAppender` nem um criado depois da instalação sem reset do contexto. Custo aceito (ambos os formatos): um PAN com dígitos colados no primeiro ou no último grupo (`14111 1111 1111 1111`) escapa da máscara. Limite: o Spring trunca o objeto lido que registra no DEBUG da leitura do corpo (`(truncated)...`) antes do log, e um PAN cortado abaixo de 13 dígitos não é reconhecível; o nível DEBUG não é o de produção.
- **Log de acesso sem query string** (decisão do usuário, 2026-10-16, aplicada na E11 do M8): nem o proxy nem a aplicação registram a query string, porque a busca de hóspedes leva nome e e-mail nela e a URL pré-assinada do MinIO leva a assinatura; também não entram `Authorization` nem `Cookie`. O log do Docker tem rotação (10 MB × 5 arquivos por serviço) em produção.
- **Métricas**: Micrometer com endpoint Prometheus.
  - Técnicas: latência, erros, pool do banco, JVM.
  - De negócio: falhas por integração, duração do fechamento, eventos pendentes no outbox, comandos offline rejeitados.
- **Alertas**: regras em `docker/prometheus/alerts.yaml`, avaliadas e entregues por Prometheus e Alertmanager (D19, M8 E18). Os alertas de backup (grupo `zeny-backup`) usam as métricas `zeny_backup_*` que o serviço `backup` expõe em `backup:9188` (`zeny_backup_last_full_completion_timestamp_seconds`, `zeny_backup_wal_last_archived_timestamp_seconds`, `zeny_backup_wal_last_failed_timestamp_seconds`, `zeny_backup_wal_ready_count`, `zeny_backup_wal_oldest_ready_timestamp_seconds`, `zeny_backup_collect_success` e `zeny_backup_metrics_collected_timestamp_seconds`). Nenhum alerta leva dado pessoal: rótulos e anotações só com contagens, durações e nomes técnicos. Decisões da etapa, sob a D19:
  - **Receptor: e-mail por SMTP**, com o destino em `ZENY_ALERT_*` do `docker/.env` (obrigatório no override de produção, TLS exigido) e a prova da autenticação no alerta de teste (`docs/operacao/implantacao.md`). Alternativas descartadas: Telegram e webhook (um bot ou um serviço a mais para manter). É revisável pelo usuário.
  - **Métricas do backup: coletor em shell com `busybox httpd` no próprio `backup`.** Uma métrica na `api` daria a ela a credencial do repositório de backup, contra a direção da E14 (a `api` perde credenciais, não ganha). Descartados: `postgres_exporter` (não lê o `pgbackrest info`); `pgbackrest_exporter` e `node-exporter` (imagens de terceiros a mais para manter); Pushgateway (a semântica de *staleness* é a errada: a métrica velha continua "viva" e esconderia o coletor parado).
  - **Configuração do Alertmanager gerada na partida**, com validação das variáveis e a senha SMTP só num arquivo de modo 600 num tmpfs, porque o Alertmanager não expande variáveis de ambiente na configuração: o entrypoint recusa valor com aspas, quebra de linha, `#` ou `{{` (a mensagem nomeia a variável, nunca o valor) em vez de gerar YAML injetado.
- **Health**: liveness e readiness. A saúde de cada integração sai por endpoint de status e métricas, sem `HealthIndicator`: a readiness não depende de provedor externo.
- **Tracing**: OpenTelemetry opcional.
- **Painel de integrações** (RF-DIS-06) alimentado pelos logs de integração no banco.

---

## 17. Testes e qualidade

| Nível | Ferramentas | Foco |
|---|---|---|
| Domínio | JUnit 5, Kotest assertions, MockK | Regras: preço, políticas, transições de estado, limites, créditos de limpeza |
| Módulo | `@ApplicationModuleTest` e `Scenario` do Spring Modulith | Caso de uso → eventos publicados → efeitos em outros módulos |
| Integração | Testcontainers (PostgreSQL, MinIO), WireMock | Repositórios, constraints (`EXCLUDE`, contadores), adapters de provedores |
| Arquitetura | `ApplicationModules.verify()`, ArchUnit | Ciclos entre módulos, acesso a pacotes internos, camadas dentro do módulo |
| Contrato | Geração do OpenAPI e `oasdiff` | Sem quebra silenciosa da API |
| Estático | detekt, ktlint, Kover (cobertura) | Estilo e cobertura nos módulos críticos |

A CI (GitHub Actions, `.github/workflows/ci.yml`) roda build, testes, verificação de módulos, conferência dos lockfiles, diff do contrato e build da imagem. O Spring Modulith também gera a **documentação dos módulos** (diagramas e canvas) como artefato do build.

---

## 18. Riscos e decisões pendentes

| Risco / pendência | Impacto | Mitigação |
|---|---|---|
| ~~Servidor local ou nuvem ainda indefinido (Q-06)~~ **Decidido: VPS na nuvem (D20, 2026-11-27)** | Integrações via webhook; backup no S3 da nuvem; acesso por HTTPS público | Override de produção, `preflight.sh`, smoke test e `docs/operacao/implantacao.md` (M8 E11); a arquitetura segue suportando o servidor no hotel |
| Recorte de inauguração (03/12/2026): migrações ainda pela `api` (E14), sem re-cifragem (E15), sem alerta entregue (E18) | A `api` guarda as credenciais do dono dos schemas; uma chave de cifragem comprometida não sai do anel; ninguém é avisado de uma falha | Risco aceito pelo usuário; monitor externo simples e verificação diária do backup (`docs/operacao/implantacao.md`); as três etapas entram logo depois da inauguração |
| Escolha do channel manager (Q-05) | Omnibees exige conector certificado (prazo); HotelRunner tem API pública com pull | Porta neutra `ChannelManagerProvider`; começar pelo provedor com API aberta |
| TEF vs. Smart POS (Q-05, Q-13) | TEF exige biblioteca nos clientes desktop/PDV; Smart POS pode ser só servidor | `PaymentIntent` neutro; resultado do terminal sempre reportado à API |
| Evolução da API FNRH (v2.x) e tramitação dos PDLs no Senado | Mudanças de campos ou obrigatoriedade | Adapter isolado; validação contra os domínios oficiais; monitorar o MTur |
| Reforma tributária (IBS/CBS, Simples a partir de 2027) | Campos e regras fiscais mudando | Middleware fiscal absorve o layout; perfis fiscais configuráveis por código |
| Atrito Kotlin + JPA (classes finais, construtor sem argumentos, lazy loading) | Produtividade | Plugins `kotlin-jpa` e `allopen`; agregados pequenos; leituras via SQL; jOOQ como plano B |
| Conflitos de sincronização offline | Inconsistência de status | Comandos factuais e idempotentes; servidor decide; sinalização para a governanta |
| Volume de escopo (sistema completo) para equipe pequena | Prazo | Fases do SPEC §9; módulos independentes; fundação primeiro |
