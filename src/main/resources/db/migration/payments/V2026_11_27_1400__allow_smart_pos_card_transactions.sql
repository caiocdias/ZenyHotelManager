-- Venda de cartão do Smart POS na transação de cartão (M7 E18, D7 do plano; RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- payments.card_transaction (V2026_11_27_1000) passa a guardar também a venda que a verificação pela consulta ao
-- provedor achou aprovada no terminal Smart POS: mode SMART_POS, source PROVIDER, o apelido do terminal em terminal_id,
-- o código do provedor em acquirer e o id do pagamento no adquirente em provider_payment_id (coluna nova). O Smart POS
-- não tem NSU: a venda aprovada é identificada pelo provider_payment_id, único por tipo (o mesmo pagamento visto duas
-- vezes é uma transação só). Nunca o número do cartão nem o CVV (RNF-10): o id do pagamento tem formato fechado, e o
-- que parece um número de cartão é recusado antes de chegar aqui.
--
-- Coerência por modo: o TEF é sempre o reporte do cliente (CLIENT_REPORT) e o aprovado tem NSU; o Smart POS é sempre o
-- provedor (PROVIDER), sem NSU, e o aprovado tem provider_payment_id.
--
-- A tabela é append-only e já tem linhas: a coluna nova é nula e sem valor padrão (nenhuma linha é reescrita nem passa
-- pelo trigger de UPDATE); toda linha existente é TEF, CLIENT_REPORT, com provider_payment_id nulo, então os CHECK
-- novos valem para ela. O trigger card_transaction_immutable e o REVOKE da V2026_11_27_1000 seguem como estão.
ALTER TABLE payments.card_transaction
    ADD COLUMN provider_payment_id VARCHAR(40);

ALTER TABLE payments.card_transaction
    DROP CONSTRAINT card_transaction_mode_ck,
    ADD CONSTRAINT card_transaction_mode_ck CHECK (mode IN ('TEF', 'SMART_POS')),
    DROP CONSTRAINT card_transaction_source_ck,
    ADD CONSTRAINT card_transaction_source_ck CHECK (source IN ('CLIENT_REPORT', 'PROVIDER')),
    ADD CONSTRAINT card_transaction_provider_payment_ck CHECK (
        provider_payment_id IS NULL OR provider_payment_id ~ '^[A-Z0-9]{1,40}$'),
    ADD CONSTRAINT card_transaction_mode_source_ck CHECK (
        (mode = 'TEF' AND source = 'CLIENT_REPORT' AND provider_payment_id IS NULL)
            OR (mode = 'SMART_POS' AND source = 'PROVIDER' AND nsu IS NULL)),
    -- Aprovado: nunca código de recusa, RECORDED ou DISCREPANCY, com o NSU no TEF e o id do pagamento no Smart POS.
    -- Recusado: sempre DECLINED.
    DROP CONSTRAINT card_transaction_coherence_ck,
    ADD CONSTRAINT card_transaction_coherence_ck CHECK (
        (result = 'APPROVED' AND decline_code IS NULL AND outcome IN ('RECORDED', 'DISCREPANCY')
            AND ((mode = 'TEF' AND nsu IS NOT NULL) OR (mode = 'SMART_POS' AND provider_payment_id IS NOT NULL)))
            OR (result = 'DECLINED' AND outcome = 'DECLINED'));

-- O mesmo pagamento do adquirente no mesmo tipo é uma transação só: a verificação repetida (o job, o aviso) e a corrida
-- entre duas verificações terminam neste índice.
CREATE UNIQUE INDEX card_transaction_provider_payment_uk ON payments.card_transaction (provider_payment_id, kind)
    WHERE provider_payment_id IS NOT NULL;
