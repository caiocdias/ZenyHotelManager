# 0001. Conhecimento técnico do projeto no repositório

- Status: Aceita
- Data: 2026-12-03

## Contexto

As decisões D1–D20 estão em `docs/ARCHITECTURE.md` §2. Até 2026-12-03, as convenções de implementação, as regras de cada módulo e as decisões tomadas durante os marcos ficavam fora do repositório, numa base de conhecimento pessoal do mantenedor carregada nas sessões por hook. O conhecimento se separava do código que descreve e não era versionado com ele.

## Decisão

- A referência técnica vive no repositório: `docs/platform/` (convenções transversais), `docs/modules/<módulo>.md` (o que o código de cada módulo não mostra) e `docs/adr/` (decisões).
- `docs/ARCHITECTURE.md` §2 continua sendo o registro das decisões D1–D20. Decisão nova, ou que substitui uma delas, vira ADR em `docs/adr/NNNN-<titulo>.md`; ADR superado não é reescrito, ganha um novo com `Substitui: NNNN`.
- Mudou um comportamento descrito num doc: o doc muda no mesmo commit do código.

## Consequências

- O `CLAUDE.md` fica curto: comandos, armadilhas e onde está cada doc.
- Os handoffs antigos dos roadmaps que citam notas de tema ou "seção X do `CLAUDE.md`" valem pela tabela de correspondência de `docs/roadmaps/README.md`.
- Estado e handoffs das etapas continuam nos roadmaps, não nos docs de módulo.
