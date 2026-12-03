# Relatório do testador, M7 E28 (diff 48eab02..2d49298)

Commit: 915471d test(endofday): ataque do testador à etapa 600 e ajuste de dois testes ao contrato novo (Soul: testador).

## Testes ajustados ao contrato novo
- RoomsAndPreAuthorizationStepsAttackTest (pré-autorização): confere só a própria conta (`raised` sem o folio dela), resultado `NOT_APPLICABLE` se nada levantado, senão `DONE`; a caução da reserva passou a vencer em 80 dias (a validade máxima é 90; com +5 dias ela caía na janela por causa do relógio avançado por outros testes). Continua afirmando que a caução fica intacta.
- EndOfDayRealRunTest: 600 é `NOT_APPLICABLE` se e só se não há pendência da 600 na execução, senão `DONE`.
- CardPreAuthorizationsStepTest (do dev): o aviso agrupado é comparado só nos tipos `CARD_` (outros testes deixam turno aberto/FNRH no banco compartilhado; o teste falhava quando rodado com outras classes). Helper `deposit` passou a gravar `captured_amount`/`released_amount` conforme a situação (constraint).

## Testes novos (CardPreAuthorizationsStepTest)
1. captured/released/declined/pending nunca apontadas (TEF e Smart POS, e manual liberada); só a AUTHORIZED viva é.
2. TEF vencida acumulada (5) não empurra a viva para fora do corte e não é apontada.
3. Pendência só com ids/códigos/instantes (regex do formato) e aviso sem NSU, bandeira, 4 últimos, terminal, valor.

## Já coberto pelos testes do dev (conferido, não repetido)
Smart POS com liberação pedida, TEF/manual vencidas, Smart POS vencida (EXPIRED_HOLDING), bordas from/to (CardAuthorizationRequestsExpiringTest), retomada após falha na 600 e em etapa posterior, horizonte fora de PT0S..P30D (CardPreAuthorizationsPropertiesTest), limite/ordem de `cardAuthorizationsToReview` (CardAuthorizationsExpiringTest).

## Verificação
`./gradlew --no-daemon test` nas classes: CardPreAuthorizationsStepTest (8), RoomsAndPreAuthorizationStepsTest (3), RoomsAndPreAuthorizationStepsAttackTest (10), EndOfDayRealRunTest (3), CardPreAuthorizationsPropertiesTest (3), CardAuthorizationRequestsExpiringTest (7), CardAuthorizationsExpiringTest (2), ModularityTest (24): 60 testes, 0 falhas, BUILD SUCCESSFUL. `./gradlew lint`: BUILD SUCCESSFUL.

## Defeitos de produção
Nenhum encontrado.

## Não atacado
Captura total/parcial manual por API (precisa de turno de caixa; só liberada foi coberta pela API; CAPTURED integrada por SQL); horizonte inválido falhando o boot do contexto completo (só o teste unitário de properties); concorrência.
