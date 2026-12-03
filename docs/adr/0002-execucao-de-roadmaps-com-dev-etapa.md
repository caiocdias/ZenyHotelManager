# 0002. Execução de roadmaps com `/dev:etapa`

- Status: Aceita
- Data: 2026-12-03

## Contexto

Desde 2026-10-27 as etapas eram executadas por uma sessão orquestradora com subagentes por papel (desenvolvedor, testador, revisores) e publicavam, no fechamento, uma atualização da referência técnica fora do repositório. Com a referência no repositório (ADR 0001), esse fechamento perde o objeto.

## Decisão

- Cada etapa de roadmap é executada com `/dev:etapa <roadmap>` numa sessão: plano curto no handoff, TDD, verificação rápida, gate, uma revisão independente no fim e merge local na `main`.
- O protocolo de execução antigo escrito nos roadmaps (orquestrador, souls, captura de atualização) deixa de valer; do roadmap valem o cabeçalho, o índice, as etapas e os handoffs.
- Continua valendo: branch `roadmap/<slug>`, merge local na `main` com o gate verde, push e deploy sempre do usuário.

## Consequências

- A etapa que muda comportamento descrito em `docs/` atualiza o doc no mesmo commit (ADR 0001).
- O gate (`./gradlew build`) leva de 25 a 55 min nesta máquina, acima dos 10 min por comando que a skill espera; isso precisa ser tratado na skill ou no gate.
