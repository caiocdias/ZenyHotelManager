# 0017. Políticas não versionadas, plano derivado na leitura e semântica das restrições

- Status: Aceita
- Data: 2026-10-20

## Contexto

Decisões do usuário na revisão do M4 sobre o modelo de tarifas (RN-15).

## Decisão

- Políticas tarifárias não são versionadas: o `PUT` vale na hora, e a reserva copia os termos (com id e `version`) na criação e na troca de plano; multa, no-show e confirmação leem só a cópia.
- Plano derivado é calculado na leitura, nunca tem linhas de preço, arredonda em cada nível e tem até 5 níveis; valor ≤ 0 significa ocupação sem preço.
- Restrições de venda: a do tipo de UH tem precedência sobre a geral campo a campo; `closed` por noite; CTA e CTD só na data exata; estadia mínima e máxima e antecedência contadas "on arrival" pela data operacional.
- Alterar ou retirar preço gravado, ou a derivação, de plano ativo (ou base de plano ativo) pede `rates.prices.override` ou aprovação de superior (H9); a aprovação vincula a ação e o plano, não as datas nem os valores.

## Consequências

- Sem histórico de versões no `rates`; a view `report_rate_prices` não traz os derivados.
- A semântica das restrições é o contrato que o `distribution` terá de mapear para o channel manager.
- Detalhes em `docs/modules/rates.md`.
