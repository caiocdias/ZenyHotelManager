---
paths:
  - "src/test/**"
---
- O banco é compartilhado: afirme só sobre os próprios dados (filtre pela referência ou meça por diferença); nunca conte globalmente.
- Datas a partir de `HotelApi.currentBusinessDate()`; nunca avance a data nem rode o fechamento fora de `@EndOfDayIntegrationTest`.
- Devolva no `finally` o relógio, o perfil do hotel e as configurações que mudou.
- Job novo ganha adiamento em `src/test/resources/config/application.yaml`.
- Nada de `sleep` cego: use `pg_blocking_pids`, latch ou a espera da ferramenta (WireMock).
- Para provar "nada publicado", confira o outbox, não o `Scenario`.
- Tipo de aviso, permissão e schema novos entram nas listas exatas dos testes que os enumeram.
- Não crie contexto Spring novo sem necessidade (cache limitado a 16).

Detalhes: docs/platform/testes.md e ADR 0014.
