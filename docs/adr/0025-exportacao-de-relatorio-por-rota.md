# 0025. Exportação de relatório por rota própria por formato

- Status: Aceita
- Data: 2026-11-20

## Contexto

O roadmap previa `?format=` na exportação dos relatórios (M6 E09). Decisão do orquestrador, revisável pelo usuário.

## Decisão

- Uma rota por formato (`…/csv`, `…/xlsx`), sem negociação por `Accept`, com `Cache-Control: no-store`; CSV em pt-BR com BOM e `;`. Segue o precedente dos documentos impressos (ARCHITECTURE §7).

## Consequências

- Um `operationId` por formato. Detalhes em `docs/modules/reporting.md`.
