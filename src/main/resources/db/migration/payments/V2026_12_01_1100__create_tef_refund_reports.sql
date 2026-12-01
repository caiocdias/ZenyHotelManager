-- O reporte do estorno do cartão TEF (M7 E25, ARCHITECTURE §12.2; RN-03, RNF-10).
--
-- O que o terminal reportou do estorno pedido em payments.tef_refund, no molde de payments.card_authorization_report
-- (E19): append-only (a correção é linha nova), os mesmos formatos do M3 e da E03 e nenhuma coluna para o número do
-- cartão nem o CVV. outcome é o que o reporte fez com a devolução: RECORDED (confirmou a devolução pedida),
-- DISCREPANCY (aprovado com a devolução já final, gravado para a conciliação) ou DECLINED (recusou a devolução pedida).
-- O par terminal+NSU é uma operação só no terminal: aqui o índice único; entre esta tabela, payments.card_transaction e
-- payments.card_authorization_report a conferência é do serviço, sob as travas (a corrida entre tabelas fica para a E05).
CREATE TABLE payments.tef_refund_report
(
    id                 UUID                     NOT NULL,
    refund_id          UUID                     NOT NULL,
    terminal_id        VARCHAR(32)              NOT NULL,
    acquirer           VARCHAR(30),
    nsu                VARCHAR(20),
    authorization_code VARCHAR(20),
    brand              VARCHAR(20),
    last4              CHAR(4),
    amount             NUMERIC(14, 2)           NOT NULL,
    result             VARCHAR(20)              NOT NULL,
    outcome            VARCHAR(20)              NOT NULL,
    decline_code       VARCHAR(6),
    reported_by        UUID,
    reported_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT tef_refund_report_pk PRIMARY KEY (id),
    CONSTRAINT tef_refund_report_refund_fk FOREIGN KEY (refund_id) REFERENCES payments.tef_refund (refund_id),
    CONSTRAINT tef_refund_report_terminal_ck CHECK (terminal_id ~ '^[A-Z0-9_-]{1,32}$'
        AND length(regexp_replace(terminal_id, '[^0-9]', '', 'g')) <= 12),
    CONSTRAINT tef_refund_report_acquirer_ck CHECK (acquirer IS NULL OR (acquirer ~ '^[A-Z0-9_]{1,30}$'
        AND length(regexp_replace(acquirer, '[^0-9]', '', 'g')) <= 12)),
    CONSTRAINT tef_refund_report_nsu_ck CHECK (nsu IS NULL OR
        (nsu ~ '^[A-Z0-9]{1,20}$' AND length(regexp_replace(nsu, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT tef_refund_report_authorization_code_ck CHECK (authorization_code IS NULL OR
        (authorization_code ~ '^[A-Z0-9]{1,20}$'
            AND length(regexp_replace(authorization_code, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT tef_refund_report_brand_ck CHECK (brand IS NULL OR brand ~ '^[A-Z][A-Z ]{0,19}$'),
    CONSTRAINT tef_refund_report_last4_ck CHECK (last4 IS NULL OR last4 ~ '^[0-9]{4}$'),
    CONSTRAINT tef_refund_report_amount_ck CHECK (amount > 0),
    CONSTRAINT tef_refund_report_result_ck CHECK (result IN ('APPROVED', 'DECLINED')),
    CONSTRAINT tef_refund_report_outcome_ck CHECK (outcome IN ('RECORDED', 'DISCREPANCY', 'DECLINED')),
    CONSTRAINT tef_refund_report_decline_code_ck CHECK (decline_code IS NULL OR decline_code ~ '^[0-9A-Z]{1,6}$'),
    CONSTRAINT tef_refund_report_coherence_ck CHECK (
        (result = 'APPROVED' AND nsu IS NOT NULL AND decline_code IS NULL AND outcome IN ('RECORDED', 'DISCREPANCY'))
            OR (result = 'DECLINED' AND outcome = 'DECLINED'))
);

-- O mesmo NSU no mesmo terminal é um reporte só (a idempotência); a corrida entre dois reportes do mesmo par termina
-- neste índice.
CREATE UNIQUE INDEX tef_refund_report_terminal_nsu_uk
    ON payments.tef_refund_report (terminal_id, nsu) WHERE nsu IS NOT NULL;

CREATE INDEX tef_refund_report_refund_idx ON payments.tef_refund_report (refund_id, reported_at);

CREATE TRIGGER tef_refund_report_immutable
    BEFORE UPDATE OR DELETE
    ON payments.tef_refund_report
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.tef_refund_report FROM "${app_role}";
