---
paths:
  - "src/main/kotlin/com/zeny/hotel/rates/**"
---
- Escrita de preço ou derivação toma a trava `rates.derivations` antes de `ratePlanForUpdate`.
- Nunca grave linha de preço para plano derivado.
- Preço de criança ausente nunca cai no adulto extra.
- Antecedência e período pela data operacional, nunca pelo relógio; restrições não se herdam entre planos.
- Plano ativo nunca fica com política ou pacote desativado: trave antes de conferir.

Detalhes: docs/modules/rates.md e ADR 0017.
