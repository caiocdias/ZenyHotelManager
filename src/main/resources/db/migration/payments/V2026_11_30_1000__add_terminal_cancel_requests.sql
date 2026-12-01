-- Cancelamento, no terminal, da order da intenção Smart POS vencida (M7 E24): o pedido ao provedor ganha a operação
-- CANCEL_TERMINAL_OPERATION, um por intenção (a referência idempotente é nova do servidor, distinta da do pedido da
-- order). Só alarga o CHECK de operation e cria o índice único; nenhuma linha existente é reescrita (produção).
-- Custo aceito: a versão anterior da api sobe com a migração aplicada, mas não lê as linhas novas.
ALTER TABLE payments.provider_request
    DROP CONSTRAINT provider_request_operation_ck,
    ADD CONSTRAINT provider_request_operation_ck CHECK (
        operation IN ('CREATE_PIX_CHARGE', 'REFUND', 'START_TERMINAL_OPERATION', 'CANCEL_TERMINAL_OPERATION'));

-- Um cancelamento por intenção: o índice recusa o segundo, e o enfileiramento repetido não grava outro.
CREATE UNIQUE INDEX provider_request_terminal_cancel_uk ON payments.provider_request (payment_intent_id)
    WHERE operation = 'CANCEL_TERMINAL_OPERATION';
