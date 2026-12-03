# 0024. Fechamento do dia: uma execução por data e `POST` síncrono

- Status: Aceita
- Data: 2026-11-13

## Contexto

Contrato do fechamento manual (H12).

## Decisão

- `UNIQUE (business_date)` na execução, com reconciliação na retomada.
- `POST /api/v1/end-of-day/runs` responde `201`, espera até `manual-wait` (30 s) e devolve a execução no estado em que estiver, inclusive `RUNNING`; o gatilho agendado só dispara o motor e volta.
- Sem integração da FNRH configurada, as pendências de submissão viram um item só, de referência fixa, apenas na `ReportingApi`; o relatório HTTP continua listando cada submissão (H24 c, 2026-11-20).

## Consequências

- `202` descartado; mudar o contrato é breaking change, e mudar a unicidade exige migração.
- Detalhes em `docs/modules/endofday.md` e `docs/modules/reporting.md`.
