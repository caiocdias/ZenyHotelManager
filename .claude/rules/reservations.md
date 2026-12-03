---
paths:
  - "src/main/kotlin/com/zeny/hotel/reservations/**"
  - "src/main/resources/db/migration/reservations/**"
  - "src/test/kotlin/com/zeny/hotel/reservations/**"
---
- Inventário só por `RoomTypeInventory.apply`, dentro da transação de escrita, com todas as mudanças numa chamada.
- Ordem das travas: reserva (`reservationForUpdate`) → bloqueio → UH (consultiva) → inventário → conta.
- Nunca releia tarifa nem política para reserva existente: use as noites e os termos copiados.
- Todo caminho que encerra uma reserva solta a UH na mesma transação.
- `GuaranteeMethod`/`GuaranteeType` mudam junto com `GuaranteeRules.accepts`, a SQL de pendentes e o `CHECK`.
- SQL de busca só com os filtros pedidos e situações como literais.
- Testes chamam `InventoryListenersQuiescence.await` antes de sync ou de ler efeito de ouvinte.

Detalhes: docs/modules/reservations.md.
