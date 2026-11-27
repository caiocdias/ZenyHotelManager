-- Cartão TEF no pedido de recebimento (E03 do M7, D4 do plano): o pedido (E15) passa a aceitar CREDIT_CARD e
-- DEBIT_CARD além de PIX, sobre a intenção TEF do schema payments. Só o CHECK de method é alargado; nenhuma coluna
-- nova (o terminal, o adquirente e a verificação vêm da transação de cartão do payments) e nenhuma linha muda.
ALTER TABLE billing.receipt_request
    DROP CONSTRAINT receipt_request_method_ck,
    ADD CONSTRAINT receipt_request_method_ck CHECK (method IN ('PIX', 'CREDIT_CARD', 'DEBIT_CARD'));
