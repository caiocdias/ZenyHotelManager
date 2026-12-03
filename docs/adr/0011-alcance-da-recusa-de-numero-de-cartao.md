# 0011. Alcance da recusa de número de cartão (PAN) na entrada

- Status: Aceita
- Data: 2026-11-27

## Contexto

A guarda contra PAN em texto livre (PCI-DSS) deu falso positivo em campos de texto livre que não tratam de pagamento.

## Decisão

- A recusa (`@NoCardNumber` com `@Valid` em cascata) vale para os DTOs de request de `billing.web`, `payments.web` e o da caução do `frontdesk`.
- O texto livre de `reservations`, `guests` e dos recados fica fora da recusa; a máscara de PAN no log vale para todos.

## Consequências

- Um PAN digitado nesses textos livres é gravado. Revisitar no M8.
- DTO novo com campo de cartão entra na lista do `CardNumberGuardArchitectureTest`.
