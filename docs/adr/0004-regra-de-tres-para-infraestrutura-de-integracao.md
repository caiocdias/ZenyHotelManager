# 0004. Regra de três para extrair a infraestrutura de integração

- Status: Aceita
- Data: 2026-11-21

## Contexto

O `payments` repetiria o padrão de porta, registro de chamadas e saneador de mensagens que o `fnrh` já tinha. Extrair cedo para o `shared` fixaria uma abstração com dois exemplos.

## Decisão

- O padrão é replicado em cada módulo de integração, sem extração para o `shared`, até a terceira integração (`fiscal`, M7 E06), quando a extração é decidida (H2 do roadmap do M7).

## Consequências

- Duplicação temporária entre `fnrh` e `payments`; diferenças conhecidas: o `fnrh` ainda ecoa a mensagem saneada, o `payments` não ecoa nenhum texto do provedor.
- A etapa do `fiscal` revisita esta decisão.
