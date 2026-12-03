# 0010. A API não expõe `DELETE`

- Status: Aceita
- Data: 2026-11-05

## Contexto

Registros de hotel são referenciados por trilha, contas, reservas e relatórios; apagar fisicamente quebra a rastreabilidade (convenção desde a M1 E03).

## Decisão

- O que "sai" é desativado: a linha fica e o dado sensível é apagado.
- Nenhum endpoint `DELETE` nem mapeamento sem método HTTP.

## Consequências

- `UserManagementTest` barra `DELETE` e mapeamento sem método em toda a API.
