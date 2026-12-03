# 0003. Inversão de dependência por porta declarada no módulo de baixo

- Status: Aceita
- Data: 2026-11-14

## Contexto

Vários módulos de camada inferior precisam de informação de módulos que dependem deles: o `guests` precisa dos dados pessoais guardados por `reservations` e `fnrh` (LGPD), o `billing` precisa descrever o dono de uma conta, o `frontdesk` precisa dos rótulos da FNRH. A aresta direta criaria ciclo no grafo do Spring Modulith.

## Decisão

- O módulo de baixo declara uma interface na raiz do pacote (API pública) e o de cima a implementa: `GuestPersonalDataContributor`, `GuestActiveStayCheck`, `GuestStayHistory`, `GuestFnrhPurgeHold` (decisão do usuário de 2026-10-17, ampliada em 2026-11-29), `FolioOwnerDescriber` e as portas do `frontdesk` para a FNRH (D-E11-11 e D-E11-12, 2026-11-12/14).
- `@NamedInterface` foi descartada.

## Consequências

- A lista de dependências do módulo de baixo não muda; o `ModularityTest` confere a aresta e que só a porta é usada.
- Todo módulo novo que guarda dado de hóspede publica um contribuidor de dados pessoais; seção repetida impede o boot.
- Detalhes em `docs/modules/guests.md`, `docs/modules/billing.md` e `docs/modules/frontdesk.md`.
