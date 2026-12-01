-- Estorno da venda Smart POS pelo reembolso total da order (M7 E24; ARCHITECTURE §12.2, "Estorno Smart POS").
--
-- 1. O pedido REFUND da venda Smart POS grava, no SENT, o id do reembolso no adquirente (1 a 35 letras, dígitos, - ou _;
--    a aplicação recusa o que tem cara de número de cartão) ou, na recusa sem id, a referência da devolução
--    ([a-z]{32}, já aceita). O formato novo entra no CHECK de remote_ref de payments.provider_request só no pedido
--    REFUND, e no de payments.integration_call (append-only) só na chamada refundOperation, alargados na mesma versão
--    (a coluna não muda): nas outras operações, os formatos seguem os de antes (texto livre continua recusado).
-- 2. A última situação vista da order (terminal_operation.last_state) ganha REFUNDED: a order reembolsada por inteiro.
-- 3. A divergência de devolução (REFUNDED_AFTER_FAILURE, NOT_DONE_AFTER_SUCCESS) da venda Smart POS não tem endToEndId:
--    observed_end_to_end_id passa a ser anulável também nesses dois tipos (as linhas Pix seguem gravando o da intenção).
--
-- Só CHECKs alargados: nenhuma linha existente é reescrita nem deixa de valer (produção). Custo aceito: a versão
-- anterior da api sobe com a migração aplicada, mas não lê as linhas novas (REFUNDED em last_state).
ALTER TABLE payments.provider_request
    DROP CONSTRAINT provider_request_remote_ref_ck,
    ADD CONSTRAINT provider_request_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^ORD[0-9A-Z]{1,32}$'
            OR (operation = 'REFUND' AND remote_ref ~ '^[A-Za-z0-9_-]{1,35}$'));

ALTER TABLE payments.integration_call
    DROP CONSTRAINT integration_call_remote_ref_ck,
    ADD CONSTRAINT integration_call_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^ORD[0-9A-Z]{1,32}$'
            OR (operation = 'refundOperation' AND remote_ref ~ '^[A-Za-z0-9_-]{1,35}$'));

ALTER TABLE payments.terminal_operation
    DROP CONSTRAINT terminal_operation_state_ck,
    ADD CONSTRAINT terminal_operation_state_ck CHECK (
        last_state IS NULL OR last_state IN ('PENDING', 'APPROVED', 'DECLINED', 'CANCELED', 'REFUNDED'));

ALTER TABLE payments.confirmation_discrepancy
    DROP CONSTRAINT confirmation_discrepancy_end_to_end_required_ck,
    ADD CONSTRAINT confirmation_discrepancy_end_to_end_required_ck CHECK (
        kind IN ('CARD_APPROVED_AFTER_FINAL', 'REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS')
            OR observed_end_to_end_id IS NOT NULL);
