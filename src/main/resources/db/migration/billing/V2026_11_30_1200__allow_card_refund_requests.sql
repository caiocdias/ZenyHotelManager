-- Estorno de cartão Smart POS pela conta (M7 E24; ARCHITECTURE §12.2, "Estorno Smart POS").
--
-- O pedido de reembolso integrado (billing.refund_request) passa a aceitar a forma de cartão do recebimento: o CHECK
-- da forma é alargado de ('PIX') para ('PIX', 'CREDIT_CARD', 'DEBIT_CARD'). Só alargado: nenhuma linha existente é
-- reescrita nem deixa de valer (produção). Custo aceito: a versão anterior da api sobe com a migração aplicada, mas não
-- lê uma linha de cartão (PaymentMethod do pedido), no molde do custo aceito da E19.
ALTER TABLE billing.refund_request
    DROP CONSTRAINT refund_request_method_ck,
    ADD CONSTRAINT refund_request_method_ck CHECK (method IN ('PIX', 'CREDIT_CARD', 'DEBIT_CARD'));
