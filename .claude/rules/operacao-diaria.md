---
paths:
  - "src/main/kotlin/com/zeny/hotel/endofday/**"
  - "src/main/kotlin/com/zeny/hotel/reporting/**"
---
- Etapa do fechamento é idempotente pela data, nunca pelo `runId`; nome de etapa é código publicado.
- Item que pode falhar roda por `EndOfDayItems` em `REQUIRES_NEW`; não capture exceção de bean `REQUIRED` dentro da etapa.
- Não troque `FOR NO KEY UPDATE` por `FOR UPDATE`.
- O `reporting` lê só views `report_*`; view nova entra em `ReportingViewsOnlyTest` e no `FakeReportingQueries`.
- `loadWithoutAuthorization` nunca é chamado de `web`.
- Pendência sem dado pessoal, com referência opaca; tipo novo só no `EndOfDayPendingKind`.

Detalhes: docs/modules/endofday.md e docs/modules/reporting.md.
