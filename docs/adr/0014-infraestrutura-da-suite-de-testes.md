# 0014. Banco compartilhado, banco isolado do fechamento e memória da suíte

- Status: Aceita
- Data: 2026-11-29

## Contexto

A suíte de integração sobe um PostgreSQL e um MinIO por Testcontainers e reaproveita contextos Spring; o fechamento do dia muda a data operacional global e não pode rodar no banco que os outros testes usam.

## Decisão

- Um banco compartilhado entre os contextos; cada teste afirma só sobre os próprios dados.
- O fechamento real roda só no banco `zeny_endofday`, no mesmo container, por `@EndOfDayIntegrationTest` (H10, 2026-11-13; revisável pelo usuário).
- Cache de no máximo 16 contextos (decisão do usuário, 2026-10-19) e heap de 3 GB no executor de testes (2026-11-29), em vez de otimizar o `ExtensibleEnumContractTest`.
- Job agendado é adiado nos testes (`src/test/resources/config/application.yaml` ou constante `*_DEFERRED`).

## Consequências

- Um contexto a mais por forma de teste do fechamento.
- O heap maior esconde crescimento de memória; fica a dívida do teste de enums.
- Regras em `docs/platform/testes.md`.
