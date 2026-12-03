# 0005. Migrações só aditivas, com versão acima da maior existente

- Status: Aceita
- Data: 2026-11-28

## Contexto

O Flyway roda com `outOfOrder` desligado e há produção ativa desde 2026-12-03. Uma branch longa com migração de timestamp abaixo da última aplicada falha no `validate`; um rollback da `api` depois de gravar valor novo de enum quebra no `valueOf` da versão anterior (aconteceu em várias etapas do M7).

## Decisão

- Toda migração tem versão maior que a maior existente em qualquer pasta de `src/main/resources/db/migration/`; antes do gate e do merge de uma branch longa, renumere as próprias migrações acima da maior da `main` sem mudar o conteúdo (`git diff --name-only main...HEAD -- src/main/resources/db/migration`).
- Migração aplicada nunca é editada (checksum); correção vai numa migração nova.
- Migração é só aditiva e compatível com a `api` anterior. Antes de voltar a `api` depois de um valor novo de enum, encerre os registros abertos que o usam.

## Consequências

- Timestamps "do futuro" são aceitos (por exemplo `fnrh/V2026_11_27_1800`).
- Convenções completas em `docs/platform/persistencia.md`.
