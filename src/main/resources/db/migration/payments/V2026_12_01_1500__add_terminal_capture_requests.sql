-- Captura da pré-autorização Smart POS (M7 E26, D3): o pedido ao provedor ganha a operação
-- CAPTURE_TERMINAL_AUTHORIZATION, com dono a intenção de captura (payment_intent_id; card_authorization_id fica nulo,
-- como nas quatro operações antigas), um por intenção. O provider_request_owner_operation_ck da V2026_12_01_1200
-- continua como está: só as duas operações da pré-autorização exigem esse dono, então a captura com dono
-- pré-autorização é recusada. A transação de cartão da captura (kind CAPTURE, source PROVIDER, NSU nulo, id do
-- pagamento presente) já cabe nos CHECKs de payments.card_transaction: nenhum é alargado aqui.
--
-- Só alarga o CHECK de operation e cria o índice único; nenhuma linha existente é reescrita (produção).
-- Custo aceito do rollback: a versão anterior da api falha no valueOf de CAPTURE_TERMINAL_AUTHORIZATION no job dos
-- pedidos e na listagem, e não faz andar as intenções de captura Smart POS pendentes; voltar a api com um desses
-- pedidos aberto exige antes encerrá-lo.
ALTER TABLE payments.provider_request
    DROP CONSTRAINT provider_request_operation_ck,
    ADD CONSTRAINT provider_request_operation_ck CHECK (
        operation IN ('CREATE_PIX_CHARGE', 'REFUND', 'START_TERMINAL_OPERATION', 'CANCEL_TERMINAL_OPERATION',
                      'START_TERMINAL_AUTHORIZATION', 'CANCEL_TERMINAL_AUTHORIZATION',
                      'CAPTURE_TERMINAL_AUTHORIZATION'));

-- Um pedido de captura por intenção: o índice recusa o segundo, e o enfileiramento repetido devolve o mesmo pedido.
CREATE UNIQUE INDEX provider_request_authorization_capture_uk ON payments.provider_request (payment_intent_id)
    WHERE operation = 'CAPTURE_TERMINAL_AUTHORIZATION';
