# 0006. Contrato de view `report_*` cuja coluna ganha valores

- Status: Aceita
- Data: 2026-11-14

## Contexto

As views `report_*` são o contrato de leitura do `reporting` (ARCHITECTURE §11). Alargar o CHECK da coluna de origem muda silenciosamente os valores que a view expõe.

## Decisão

- A migração que alarga o CHECK repete, no próprio cabeçalho, a nota do contrato da view; o teste da view lê os cabeçalhos das duas migrações.
- Enum local do `reporting` espelhado de outro módulo é guardado por teste contra os CHECKs do banco.

## Consequências

- Acrescentar valor no módulo dono quebra o teste do `reporting` de propósito, obrigando a atualizar o enum local e a view.
