# rates

Planos tarifários, políticas de cancelamento e de garantia, pacotes, preços por data e ocupação, planos derivados, temporadas, restrições de venda e a avaliação de preço e vendabilidade de uma estadia. Código em `src/main/kotlin/com/zeny/hotel/rates`, migrações em `src/main/resources/db/migration/rates`. Requisitos em `docs/SPEC.md` RF-TAR-01 a 07, §8.2.5, RN-14, RN-15 e Q-15.

## Fronteira

- Camada Hospedagem, a primeira da ordem interna `rates` < `reservations` < `frontdesk` (`docs/ARCHITECTURE.md` §3.2). Depende só de `shared`, `rooms` (`RoomsApi`), `billing` (`BillingApi`, códigos de lançamento) e `hotel` (`HotelApi`: faixas etárias de criança e data operacional) (`src/main/kotlin/com/zeny/hotel/rates/RatesModule.kt:17`). Não conhece reservas nem `iam`.
- O `reservations` nunca lê as tabelas do `rates`: tudo passa pela `RatesApi` (`src/main/kotlin/com/zeny/hotel/rates/RatesApi.kt:20`), que não confere permissão e só lê, na transação de quem chama.
- O tipo de UH é id opaco nas tabelas de vínculo (FK só dentro do schema `rates`).

## Cadastros (planos, políticas, pacotes, temporadas)

- **Nada é apagado:** sem `DELETE` na API e o trigger `rates.refuse_delete` recusa a exclusão de plano, políticas, pacote e temporada (`src/main/resources/db/migration/rates/V2026_10_20_1740__create_rates.sql:150`). Saem de verdade (com `DELETE` auditado) só os vínculos do plano retirados na edição, as linhas de preço retiradas e as linhas de restrição que ficam sem nenhum campo.
- **Referências conferidas só quando novas:** tipo de UH, política, pacote e código de lançamento que já estavam no plano ou no pacote não são conferidos de novo. Um tipo de UH desativado depois no `rooms` continua no plano (a vendabilidade o descarta); um código de lançamento desativado depois no `billing` não impede editar o pacote.
- **Invariante: um plano ativo nunca fica com política ou pacote desativado**, inclusive em escritas simultâneas. Políticas e pacotes são travados (`SELECT … FOR UPDATE`) tanto ao vincular quanto ao desativar; desativar o que um plano ativo usa é `422 *_IN_USE` (`src/main/kotlin/com/zeny/hotel/rates/application/PolicyServices.kt:92`, `:188`, `src/main/kotlin/com/zeny/hotel/rates/application/PackageService.kt:103`). Reativar um plano exige as políticas e os pacotes dele ativos.
- **Políticas não versionadas** (decisão do usuário): o `PUT` vale na hora para reservas novas; a reserva **copia os termos** (id e `version`) na criação e na troca de plano (RN-15), então as existentes nunca mudam. Quem precisa dos termos de uma reserva lê a cópia dela, nunca a política atual.
- **Prazo de cancelamento** (`deadlineHours`) conta até o horário de check-in da data de chegada, no fuso do hotel. O cálculo da multa é do `reservations` (`docs/modules/reservations.md`).
- **Pacote:** o código de lançamento é obrigatório e precisa ser do tipo `CHARGE`. `PER_STAY` só com ritmo `ON_ARRIVAL` (o banco repete em `CHECK`). O ritmo (`DAILY`/`ON_ARRIVAL`) não muda a noite a que o valor pertence; só diz quando lançar (check-in ou fechamento).
- **Categoria do plano** (`NORMAL`, `COURTESY`, `HOUSE_USE`; Q-15) é **fixa desde a criação**: o `PUT` não a recebe. Por isso a cópia na reserva (`reservation.rate_plan_category`) nunca diverge. Cortesia conta na ocupação e não no ADR; uso da casa, em nenhum dos dois.
- **Canais** (`DIRECT`, `WEBSITE`, `OTA`) são lista fixa por decisão do usuário. A OTA específica é a origem da reserva, não um canal novo.
- **Temporada** é só um atalho de período para as edições em massa: não guarda preço, e editá-la não muda os preços gravados com ela.

## Preços

- Chave `(rate_plan_id, room_type_id, stay_date)`. `oneAdult` é obrigatório na gravação; `twoAdults` e `extraAdult` (por adulto além do segundo) nulos = aquela ocupação não tem preço na data. Preço por faixa de criança em `rates.rate_price_child`.
- **Faixas de criança (H2):** as atuais são as `HotelApi.policy().childAgeBands` ou, sem faixas, uma só de 0 à `childMaxAge` (`src/main/kotlin/com/zeny/hotel/rates/domain/RatePrices.kt:182`). Cada preço de criança guarda as idades com que foi gravado. Quando o hotel muda as faixas, **nada é recalculado**: o preço numa faixa que não existe mais fica obsoleto, é ignorado e sinalizado em `obsoleteChildren` até o gestor regravar a data (`src/main/kotlin/com/zeny/hotel/rates/domain/RatePrices.kt:156`). Faixa sem preço = não vendável para criança daquela idade; **nunca cai no preço de adulto extra**.
- **Edição em massa** (`…/prices/bulk-update` e `bulk-remove`): período explícito **ou** temporada, até 366 dias por pedido (`src/main/kotlin/com/zeny/hotel/rates/domain/RatePrices.kt:389`; períodos maiores em duas chamadas), filtrado por `weekdays`. Nunca começa antes da data operacional: o período explícito que começa antes é recusado; a temporada é cortada nela. Sem `If-Match` (define o valor) e sem `@Idempotent`; um só comando SQL com `unnest` de vetores. Regravar os mesmos valores não grava trilha nem publica evento.
- **Tarifa publicada (H9):** alterar ou retirar um preço **já gravado**, a partir da data operacional, de um plano **publicado** (ativo, ou base direta ou indireta de um plano ativo, `src/main/kotlin/com/zeny/hotel/rates/application/RatePriceService.kt:148`) exige `rates.prices.manage` **e** a ação sensível `rates.prices.override` ou a aprovação de superior (`src/main/kotlin/com/zeny/hotel/rates/application/RatePriceService.kt:202`). Gravar onde não havia, regravar igual ou mexer num plano não publicado pede só `rates.prices.manage`. A aprovação vincula a ação e o plano, não as datas nem os valores. Mesma regra para trocar ou retirar a derivação de um plano publicado; a primeira derivação de um plano sem preços não pede.

## Planos derivados (RF-TAR-03, H1)

- O derivado **nunca tem linhas de preço**: os preços são calculados na leitura a partir do plano raiz (o primeiro, subindo, que não deriva), aplicando as regras do caminho em ordem e arredondando em cada nível (`src/main/kotlin/com/zeny/hotel/rates/application/RatePriceReader.kt:29`). A mudança do base aparece no derivado sem gravação. Gravar preço num derivado é `422 RATE_PLAN_DERIVED`; derivar um plano que tem preços próprios a partir da data operacional é `422 RATE_PLAN_HAS_PRICES` (retire-os antes).
- `PERCENT` aplica o percentual a cada valor. `AMOUNT` por pessoa soma uma vez por pessoa que o valor cobre (1 no de um adulto, 2 no de dois, 1 no adulto extra e em cada faixa de criança); por UH, só nas diárias de 1 e 2 adultos.
- **Valor calculado igual ou abaixo de zero deixa aquela ocupação sem preço** naquela data, como se não houvesse preço gravado (decisão do usuário: zero poria à venda uma diária grátis sem aviso; cortesia é plano `COURTESY` com preço explícito). Exceção: o valor que já era 0,00 no base continua 0,00 sob percentual (`src/main/kotlin/com/zeny/hotel/rates/domain/RatePrices.kt:71`). A lacuna segue pela cadeia e sai na leitura em `unpricedByDerivation`.
- No máximo 5 níveis na árvore, sem ciclo (`src/main/kotlin/com/zeny/hotel/rates/domain/RatePrices.kt:297`). O base pode estar inativo.
- **Trava contra ciclo:** toda escrita de derivação toma `pg_advisory_xact_lock(hashtext('rates.derivations'))` exclusiva, e toda escrita de preço a mesma em modo compartilhado, **sempre antes** da linha do plano (`ratePlanForUpdate`) (`src/main/kotlin/com/zeny/hotel/rates/infrastructure/JdbcRatePrices.kt:28`). Duas derivações opostas simultâneas nunca formam ciclo. Uma escrita nova de preço ou derivação precisa seguir essa ordem.
- As **restrições não são herdadas**: são de cada plano, inclusive do derivado. A derivação é só de preço.

## Restrições de venda (RF-TAR-05)

- Por plano, data e tipo de UH **opcional**: `room_type_id` nulo é a restrição **geral** do plano (`UNIQUE NULLS NOT DISTINCT`). Todos os campos são anuláveis (nulo = não informado; os booleanos são tri-estado).
- **Precedência campo a campo** (decisão do usuário, `src/main/kotlin/com/zeny/hotel/rates/domain/Restrictions.kt:73`): o campo informado no tipo prevalece, o não informado herda o da geral. Consequência: `closed: false` no tipo abre uma exceção sobre a geral fechada, e `minStay: 1` no tipo derruba a mínima da geral.
- **Semântica de avaliação** (decisão do usuário; também a que o channel manager deve receber) em `src/main/kotlin/com/zeny/hotel/rates/domain/StayEvaluation.kt:398`:
  - `closed` fecha qualquer noite da estadia (da chegada à véspera da saída); o fechado na data de saída não conta.
  - CTA só na data de chegada; CTD só na data de **saída** (que não é noite da estadia).
  - Estadia mínima e máxima "on arrival": valem as da data de chegada. Um channel manager com mínima por noite ("through") recebe a da chegada.
  - Antecedência mínima e máxima: dias da **data operacional** (nunca o relógio) até a chegada, contra as da data de chegada.
- **Edição parcial:** `set` (os não nulos passam a valer) e `clear` (voltam a "não informado"); os demais ficam. O mínimo acima do máximo nunca é gravado: no pedido, `400 RESTRICTION_RANGE_INVALID`; combinado com o que já está gravado, na mesma linha ou na **efetiva** de algum tipo do plano, `422 RESTRICTION_RANGE_CONFLICT`. A linha do plano é travada antes de ler as restrições, então edições simultâneas da geral e de um tipo se enfileiram.
- O tipo que saiu do plano some da leitura; as linhas dele ficam gravadas e ignoradas.

## Preço e vendabilidade de uma estadia

`RatesApi.priceFor`, `isSellable`, `stayOptions` e `rateCalendar` (tipos públicos em `src/main/kotlin/com/zeny/hotel/rates/StayPricing.kt` e `src/main/kotlin/com/zeny/hotel/rates/RateCalendar.kt`).

- **Formato** (`src/main/kotlin/com/zeny/hotel/rates/domain/StayEvaluation.kt:59`): de 1 a 365 noites; chegada igual à saída é **day use**, precificado como uma noite pela tarifa da própria data, com o pacote por estadia nela, o fechado, CTA, CTD e antecedência da data, mas sem estadia mínima nem máxima. Ao menos um adulto; a idade de cada criança em anos completos na chegada, de 0 à `childMaxAge` (acima disso a pessoa é adulta: quem chama a conta em `adults`). Fora do formato, as funções **lançam** `400 STAY_INVALID` com os campos; o resto volta como `SaleRefusal(code, message, dates)` para quem chama converter.
- **Diária da noite:** a de um adulto (com um) ou a de dois (com dois ou mais) + adulto extra × (adultos − 2) + o preço da faixa atual de cada criança, dos preços **efetivos** (já derivados). Motivos de "sem preço": `RATE_NOT_PRICED` (sem linha), `OCCUPANCY_NOT_PRICED`, `CHILD_AGE_NOT_PRICED`, `INCLUDED_PACKAGES_EXCEED_RATE`.
- **Pacotes** (todos os do plano): `PER_NIGHT` = 1 por noite, `PER_PERSON_PER_NIGHT` = adultos + crianças, `PER_STAY` = 1 só na noite da chegada (`src/main/kotlin/com/zeny/hotel/rates/domain/StayEvaluation.kt:245`). O **incluso** é parte da diária: não soma ao total e sai da hospedagem (`accommodationAmount` = diária − inclusos, para o lançamento separado da RF-FIS-04); o **adicional** soma ao total da noite. Os totais da estadia são **sempre a soma das noites**: só somas e produtos por inteiros, o único arredondamento é o da derivação.
- `priceFor` não confere plano ativo, canal, restrições nem ocupação máxima. `isSellable` confere tudo e devolve **todos** os motivos em ordem fixa (`src/main/kotlin/com/zeny/hotel/rates/domain/StayEvaluation.kt:319`): plano ou tipo inexistente (sozinhos), plano inativo, canal, tipo fora do plano, tipo desativado no `rooms`, ocupação acima do tipo, chegada antes da data operacional ou antecedência, CTA, CTD, estadia mínima e máxima, noites fechadas e, com o tipo no plano, os motivos de `priceFor` (vendável implica ter preço). Uma efetiva com mínimo acima do máximo recusa qualquer estadia.
- `stayOptions` avalia cada combinação de plano e tipo **do plano** de uma vez e devolve, para cada uma, exatamente o mesmo resultado de `isSellable` e `priceFor`: as quatro leituras passam pelo mesmo preparo no `StayEvaluator` (`src/main/kotlin/com/zeny/hotel/rates/application/StayEvaluator.kt:54`), que lê pacotes, preços e restrições **por plano e período, nunca por noite** (é o que mantém a cotação abaixo do RNF-06). Sem `ratePlanIds`, entram os planos **ativos** com algum dos tipos; com eles, inclusive desativados.
- `rateCalendar` (até 366 dias) devolve os preços efetivos por tipo e data e a restrição efetiva, só com as faixas de criança atuais (a obsoleta nunca aparece).

## Eventos

- `RatesChanged` (`src/main/kotlin/com/zeny/hotel/rates/RatesEvents.kt:26`: plano, `PRICES_SET`/`PRICES_REMOVED`/`DERIVATION_CHANGED`, tipos, período, todos os derivados afetados) e `RestrictionsChanged` (`src/main/kotlin/com/zeny/hotel/rates/RatesEvents.kt:59`: plano, `general`, tipos, campos, período). Pelo outbox, na transação, só quando algo mudou; sem autor nem valores (o consumidor relê). Na derivação, `to` nulo = da data operacional em diante. O `RestrictionsChanged` não lista derivados (as restrições não se herdam).
- Ainda **sem consumidor de produção**: o primeiro será o `distribution` (envio de ARI ao channel manager, `docs/ARCHITECTURE.md` §12). Os testes usam listeners de sonda (`RatesChangedListenerConfiguration`).

## Permissões e trilha

- Sensíveis: `rates.discounts.apply` (limite `maxPercent` em `LimitUnit.PERCENT`; Gerente sem teto, Recepcionista com 10% no modelo; conferida pelo `reservations` ao gravar diária abaixo da calculada) e `rates.prices.override` (sem limite) (`src/main/kotlin/com/zeny/hotel/rates/RatesPermissions.kt:89`, `:115`). As demais (`rates.plans.read|manage`, `rates.prices.manage`, `rates.restrictions.manage`) não são sensíveis; todas só com escopo `ALL`.
- Retratos da trilha sem texto livre: a descrição do plano entra só como `hasDescription`. As edições em massa gravam uma entrada por plano com as contagens e até 20 valores anteriores distintos, nunca linha a linha.

## Views de relatório

- `rates.report_rate_plans` (sem a descrição) e `rates.report_rate_prices` (`src/main/resources/db/migration/rates/V2026_10_22_0352__create_rate_report_views.sql`): só os preços **gravados** de adulto. Os de criança e os dos derivados, calculados na leitura, não estão nelas; quem precisar do preço efetivo usa a `RatesApi`.

## Armadilhas de teste

- Os testes de preços e restrições compartilham o contexto (`@EnableScenarios` e os listeners de sonda). Quem troca as faixas de criança do hotel pela API devolve as originais no fim (`finally`; `RatePricesTestSupport.withChildBands`).
- A antecedência depende da data operacional, não do relógio: testes de antecedência movem o `MutableClock` e o devolvem no fim.
