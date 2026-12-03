# 0018. FNRH: registro na criação da reserva e regra mínima de documentos do check-in

- Status: Aceita
- Data: 2026-11-04

## Contexto

O cancelamento na FNRH só vale no estado `CRIADA`, e o link de pré-check-in precisa existir antes da chegada. A falha da FNRH não pode bloquear o check-in (RF-FNRH-03).

## Decisão

- A reserva é registrada na FNRH na criação, sem dado pessoal; pessoa e hóspede entram no check-in (D-E07-2). Descartado: `hospedagem/registrar` só no check-in.
- O check-in exige menos documentos que a FNRH: aceita RG do menor, RNM e identidade estrangeira e não exige raça nem gênero (H11 e B2, 2026-10-22).

## Consequências

- Pré-reservas também são registradas; o no-show vai em lote, pela reserva.
- Submissão com dados insuficientes fica `INVALID`, com alerta, sem bloquear a recepção.
- Detalhes em `docs/modules/fnrh.md` e `docs/modules/frontdesk.md`.
